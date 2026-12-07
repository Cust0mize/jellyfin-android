package org.jellyfin.mobile.evkino

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.BuildConfig
import org.jellyfin.mobile.R
import org.jellyfin.mobile.player.ui.PlayerFragment
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

data class RemoteAppVersion(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val size: Long,
    val changelog: String,
)

object EvKinoUpdater {
    private const val PREFS_NAME = "evkino_updater"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
    private const val UPDATES_DIR_NAME = "updates"
    private const val APK_FILE_NAME = "HomeNAS-Kino.apk"

    @Volatile
    private var checkRunning = false

    @Volatile
    private var pendingInstallApk: File? = null

    private val VERSION_URL: String
        get() = "https://${BuildConfig.EVKINO_APP_HOST.trim()}/api/app/version.json"

    fun cleanupOldUpdates(context: Context) {
        val dir = File(context.cacheDir, UPDATES_DIR_NAME)
        if (!dir.exists()) return
        Thread {
            try {
                dir.listFiles()?.forEach { file ->
                    if (file.isFile && (file.name.endsWith(".apk") || file.name.endsWith(".part"))) {
                        file.delete()
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "EvKinoUpdater cleanup failed")
            }
        }.start()
    }

    fun resumePendingInstallIfAllowed(activity: AppCompatActivity) {
        val apk = pendingInstallApk ?: return
        if (!apk.isFile) {
            pendingInstallApk = null
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = null
            launchApkInstaller(activity, apk)
        }
    }

    fun checkForUpdates(activity: AppCompatActivity, force: Boolean = false) {
        if (checkRunning) return
        val host = BuildConfig.EVKINO_APP_HOST.trim()
        if (host.isBlank() || host.endsWith(".invalid")) return

        val prefs = activity.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastCheck = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        if (!force && now - lastCheck < CHECK_INTERVAL_MS) return

        checkRunning = true
        activity.lifecycleScope.launch {
            try {
                val remote = fetchRemoteVersion() ?: return@launch
                prefs.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()

                if (remote.versionCode <= BuildConfig.VERSION_CODE || remote.apkUrl.isBlank()) {
                    return@launch
                }

                withContext(Dispatchers.Main) {
                    if (activity.isFinishing || activity.isDestroyed) return@withContext
                    // Do not interrupt active video playback
                    val topFragment = activity.supportFragmentManager.findFragmentById(R.id.fragment_container)
                    if (topFragment is PlayerFragment) return@withContext
                    showUpdateDialog(activity, remote)
                }
            } catch (e: Exception) {
                Timber.d(e, "EvKinoUpdater check failed")
            } finally {
                checkRunning = false
            }
        }
    }

    private suspend fun fetchRemoteVersion(): RemoteAppVersion? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(VERSION_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                useCaches = false
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) return@withContext null
            val body = conn.inputStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (body.isBlank()) return@withContext null
            val json = JSONObject(body)
            RemoteAppVersion(
                versionCode = json.optInt("versionCode", 0),
                versionName = json.optString("versionName", "").trim(),
                apkUrl = json.optString("apkUrl", "").trim(),
                sha256 = json.optString("sha256", "").trim().lowercase(Locale.ROOT),
                size = json.optLong("size", 0L),
                changelog = json.optString("changelog", "").trim(),
            )
        } catch (e: Exception) {
            Timber.d(e, "EvKinoUpdater fetchRemoteVersion error")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun showUpdateDialog(activity: AppCompatActivity, info: RemoteAppVersion) {
        val sizeStr = if (info.size > 0) {
            String.format(Locale.US, " (%.1f МБ)", info.size / (1024.0 * 1024.0))
        } else {
            ""
        }
        val verLine = if (info.versionName.isNotBlank()) "v${info.versionName}$sizeStr" else "Сборка ${info.versionCode}$sizeStr"
        val message = buildString {
            append(verLine)
            if (info.changelog.isNotBlank()) {
                append("\n\n")
                append(info.changelog)
            }
        }

        AlertDialog.Builder(activity)
            .setTitle("Доступно обновление HomeNAS Kino")
            .setMessage(message)
            .setPositiveButton("Обновить") { _, _ ->
                startDownloadAndInstall(activity, info)
            }
            .setNegativeButton("Позже", null)
            .show()
    }

    private fun startDownloadAndInstall(activity: AppCompatActivity, info: RemoteAppVersion) {
        val density = activity.resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padV = (16 * density).toInt()

        val statusText = TextView(activity).apply {
            text = "Скачивание обновления… 0%"
            setPadding(0, 0, 0, (12 * density).toInt())
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = info.size <= 0
            max = 100
            progress = 0
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
            addView(statusText)
            addView(progressBar)
        }

        var downloadJob: Job? = null
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Обновление HomeNAS Kino")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("Отмена") { d, _ ->
                downloadJob?.cancel()
                d.dismiss()
            }
            .show()

        downloadJob = activity.lifecycleScope.launch {
            val result = downloadApkWithSha256(activity.applicationContext, info) { pct, mbDone, mbTotal ->
                withContext(Dispatchers.Main) {
                    if (pct >= 0) {
                        progressBar.isIndeterminate = false
                        progressBar.progress = pct
                        statusText.text = String.format(
                            Locale.US,
                            "Скачивание обновления… %d%% (%.1f / %.1f МБ)",
                            pct,
                            mbDone,
                            mbTotal,
                        )
                    } else {
                        statusText.text = String.format(Locale.US, "Скачивание обновления… %.1f МБ", mbDone)
                    }
                }
            }

            withContext(Dispatchers.Main) {
                if (dialog.isShowing) dialog.dismiss()
                if (activity.isFinishing || activity.isDestroyed) return@withContext

                result.fold(
                    onSuccess = { apkFile ->
                        proceedToInstall(activity, apkFile)
                    },
                    onFailure = { err ->
                        if (err !is CancellationException) {
                            Timber.e(err, "EvKinoUpdater download failed")
                            Toast.makeText(
                                activity,
                                err.message ?: "Не удалось скачать обновление",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    },
                )
            }
        }
    }

    private suspend fun downloadApkWithSha256(
        context: Context,
        info: RemoteAppVersion,
        onProgress: suspend (pct: Int, mbDone: Double, mbTotal: Double) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, UPDATES_DIR_NAME).apply { mkdirs() }
        val partFile = File(dir, "$APK_FILE_NAME.part")
        val finalFile = File(dir, APK_FILE_NAME)
        partFile.delete()

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
            }
            if (conn.responseCode !in 200..299) {
                return@withContext Result.failure(IllegalStateException("Сервер вернул HTTP ${conn.responseCode}"))
            }

            val totalBytes = conn.contentLengthLong.takeIf { it > 0 } ?: info.size
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var downloaded = 0L
            var lastReportMs = 0L

            conn.inputStream.use { input ->
                partFile.outputStream().use { output ->
                    while (true) {
                        if (!isActive) throw CancellationException("Download cancelled")
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 200L) {
                            lastReportMs = now
                            val mbDone = downloaded / (1024.0 * 1024.0)
                            val mbTotal = totalBytes / (1024.0 * 1024.0)
                            val pct = if (totalBytes > 0) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else -1
                            onProgress(pct, mbDone, mbTotal)
                        }
                    }
                }
            }

            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (info.sha256.isNotBlank() && !actualSha.equals(info.sha256, ignoreCase = true)) {
                partFile.delete()
                return@withContext Result.failure(
                    IllegalStateException("Ошибка проверки SHA-256 файла обновления"),
                )
            }

            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            Result.success(finalFile)
        } catch (e: CancellationException) {
            partFile.delete()
            throw e
        } catch (e: Exception) {
            partFile.delete()
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun proceedToInstall(activity: AppCompatActivity, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            AlertDialog.Builder(activity)
                .setTitle("Разрешите установку обновлений")
                .setMessage("Включите «Установка неизвестных приложений» для HomeNAS Kino, затем вернитесь назад — установка продолжится автоматически.")
                .setPositiveButton("Открыть настройки") { _, _ ->
                    val settingsIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}"),
                    )
                    activity.startActivity(settingsIntent)
                }
                .setNegativeButton("Позже") { _, _ ->
                    pendingInstallApk = null
                }
                .show()
            return
        }
        launchApkInstaller(activity, apkFile)
    }

    private fun launchApkInstaller(activity: AppCompatActivity, apkFile: File) {
        try {
            val contentUri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile,
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(installIntent)
        } catch (e: Exception) {
            Timber.e(e, "EvKinoUpdater launchApkInstaller failed")
            Toast.makeText(activity, "Не удалось запустить установщик: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
