package org.jellyfin.mobile

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jellyfin.mobile.app.ApiClientController
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.data.entity.UserEntity
import org.jellyfin.mobile.evkino.DeepLinkAction
import org.jellyfin.mobile.evkino.EvKinoHelper
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.util.UUID

class MainViewModel(
    app: Application,
    private val apiClientController: ApiClientController,
) : AndroidViewModel(app) {
    private val _serverState: MutableStateFlow<ServerState> = MutableStateFlow(ServerState.Pending)
    val serverState: StateFlow<ServerState> get() = _serverState

    private val _userState: MutableStateFlow<UserState> = MutableStateFlow(UserState.Pending)
    val userState: StateFlow<UserState> get() = _userState

    private val _deepLinkEvents = MutableSharedFlow<DeepLinkAction>(extraBufferCapacity = 4)
    val deepLinkEvents: SharedFlow<DeepLinkAction> get() = _deepLinkEvents

    private val switchMutex = Mutex()

    @Volatile
    private var pendingCredentialsJson: String? = null

    @Volatile
    private var pendingItemId: String? = null

    @Volatile
    private var pendingServerId: String? = null

    @Volatile
    private var started = false

    @Volatile
    private var lastRouteProbeMs: Long = 0L

    /**
     * Single cold-start entry point called from MainActivity.onCreate() so there is
     * never a race between default server probing and deep-link 1-click redeem.
     */
    fun onAppStart(intent: Intent?) {
        val target = EvKinoHelper.parseIntent(intent)
        if (target != null) {
            started = true
            handleDeepLink(intent)
            return
        }
        if (started) return
        started = true
        viewModelScope.launch {
            ensureDefaultServer()
        }
    }

    /**
     * Switch active server URL while preserving the saved Room user/token and preparing
     * WebView localStorage credentials for the new origin (so LAN <-> CrazeDNS never logs out).
     * Must be called under [switchMutex].
     */
    private suspend fun switchServerPreservingUserLocked(targetUrl: String) {
        val normalizedTarget = targetUrl.trim().trimEnd('/')
        val savedServer = apiClientController.loadSavedServer()
        val savedUser = apiClientController.loadSavedUser()
        val currentHost = savedServer?.hostname?.trim()?.trimEnd('/')

        if (savedServer == null || !currentHost.equals(normalizedTarget, ignoreCase = true)) {
            apiClientController.setupServer(normalizedTarget)
            val newServer = apiClientController.loadSavedServer()
            val token = savedUser?.accessToken
            if (newServer != null && savedUser != null && !token.isNullOrBlank()) {
                apiClientController.setupUser(newServer.id, savedUser.userId, token)
                pendingCredentialsJson = EvKinoHelper.buildCredentialsJson(
                    serverUrl = normalizedTarget,
                    serverId = EvKinoHelper.DEFAULT_SERVER_ID,
                    userId = savedUser.userId.toString().replace("-", ""),
                    accessToken = token,
                )
            }
        }
        refreshServer()
        refreshUser()
    }

    private suspend fun ensureDefaultServer() {
        val bestUrl = EvKinoHelper.resolveBestServerUrl()
        lastRouteProbeMs = System.currentTimeMillis()
        switchMutex.withLock {
            switchServerPreservingUserLocked(bestUrl)
        }
    }

    /**
     * Automatic fallback from LAN URL to CrazeDNS public URL when leaving home Wi-Fi (e.g. Wi-Fi -> 4G).
     */
    fun fallbackToPublicServer() {
        viewModelScope.launch {
            Timber.i("EvKino: LAN unreachable, falling back to %s", EvKinoHelper.DEFAULT_SERVER_URL)
            lastRouteProbeMs = System.currentTimeMillis()
            switchMutex.withLock {
                switchServerPreservingUserLocked(EvKinoHelper.DEFAULT_SERVER_URL)
            }
        }
    }

    /**
     * Re-evaluate LAN <-> CrazeDNS when returning from background (e.g. returning home onto Wi-Fi).
     * Throttled to avoid redundant probes on rapid app switches.
     */
    fun refreshRouteIfNeeded() {
        if (EvKinoHelper.LAN_SERVER_URL.isBlank()) return
        val currentState = _serverState.value
        if (currentState !is ServerState.Available) return
        val now = System.currentTimeMillis()
        if (now - lastRouteProbeMs < 15_000L) return
        lastRouteProbeMs = now

        viewModelScope.launch {
            val bestUrl = EvKinoHelper.resolveBestServerUrl().trim().trimEnd('/')
            if (bestUrl.isBlank()) return@launch
            switchMutex.withLock {
                val liveHost = _serverState.value.server?.hostname?.trim()?.trimEnd('/')
                if (liveHost != null && !liveHost.equals(bestUrl, ignoreCase = true)) {
                    Timber.i("EvKino: route changed on resume (%s -> %s), switching seamlessly", liveHost, bestUrl)
                    switchServerPreservingUserLocked(bestUrl)
                }
            }
        }
    }

    fun consumePendingCredentials(): String? {
        val v = pendingCredentialsJson
        pendingCredentialsJson = null
        return v
    }

    fun consumePendingItem(): Pair<String, String>? {
        val id = pendingItemId ?: return null
        val srv = pendingServerId ?: EvKinoHelper.DEFAULT_SERVER_ID
        pendingItemId = null
        pendingServerId = null
        return id to srv
    }

    fun handleDeepLink(intent: Intent?) {
        val target = EvKinoHelper.parseIntent(intent) ?: return
        lastRouteProbeMs = System.currentTimeMillis()

        viewModelScope.launch {
            if (target.authCode != null) {
                val redeemed = EvKinoHelper.redeemCode(target.authCode)
                if (redeemed != null) {
                    val bestUrl = EvKinoHelper.resolveBestServerUrl().ifBlank { redeemed.serverUrl }
                    lastRouteProbeMs = System.currentTimeMillis()
                    switchMutex.withLock {
                        val alreadyAvailable = _serverState.value is ServerState.Available
                        val prevHost = _serverState.value.server?.hostname?.trim()?.trimEnd('/')
                        val sameHost = alreadyAvailable && prevHost.equals(bestUrl.trimEnd('/'), ignoreCase = true)

                        pendingCredentialsJson = EvKinoHelper.buildCredentialsJson(
                            serverUrl = bestUrl,
                            serverId = redeemed.serverId,
                            userId = redeemed.userId,
                            accessToken = redeemed.accessToken,
                        )
                        if (sameHost) {
                            // Warm-start on same origin -> clear pendingItem so it never resurfaces later
                            pendingItemId = null
                            pendingServerId = null
                        } else {
                            pendingItemId = target.itemId
                            pendingServerId = redeemed.serverId
                        }

                        apiClientController.setupServer(bestUrl)
                        val savedSrv = apiClientController.loadSavedServer()
                        val userUuid = redeemed.userId.toUUIDOrNull()
                        if (savedSrv != null && userUuid != null) {
                            apiClientController.setupUser(savedSrv.id, userUuid, redeemed.accessToken)
                        }
                        refreshServer()
                        refreshUser()

                        if (sameHost) {
                            _deepLinkEvents.tryEmit(
                                DeepLinkAction(
                                    reloadWithCreds = true,
                                    itemId = target.itemId,
                                    serverId = redeemed.serverId,
                                ),
                            )
                        }
                    }
                    return@launch
                }
            }

            // No auth code (or expired code) -> still ensure best server & navigate to item!
            val bestUrl = EvKinoHelper.resolveBestServerUrl()
            lastRouteProbeMs = System.currentTimeMillis()
            switchMutex.withLock {
                val alreadyAvailable = _serverState.value is ServerState.Available
                val prevHost = _serverState.value.server?.hostname?.trim()?.trimEnd('/')
                val sameHost = alreadyAvailable && prevHost.equals(bestUrl.trimEnd('/'), ignoreCase = true)

                if (sameHost && target.itemId != null) {
                    pendingItemId = null
                    pendingServerId = null
                    _deepLinkEvents.tryEmit(
                        DeepLinkAction(
                            reloadWithCreds = false,
                            itemId = target.itemId,
                            serverId = target.serverId,
                        ),
                    )
                } else {
                    if (target.itemId != null) {
                        pendingItemId = target.itemId
                        pendingServerId = target.serverId
                    }
                    switchServerPreservingUserLocked(bestUrl)
                }
            }
        }
    }

    suspend fun switchServer(hostname: String) {
        switchMutex.withLock {
            apiClientController.setupServer(hostname)
            refreshServer()
            refreshUser()
        }
    }

    suspend fun setupUser(serverId: Long, userId: UUID, accessToken: String) {
        apiClientController.setupUser(serverId, userId, accessToken)
        refreshUser()
    }

    private suspend fun refreshServer() {
        val serverEntity = apiClientController.loadSavedServer()
        _serverState.value = serverEntity?.let { entity -> ServerState.Available(entity) } ?: ServerState.Unset
    }

    private suspend fun refreshUser() {
        val userEntity = apiClientController.loadSavedUser()
        _userState.value = userEntity?.let { entity -> UserState.Available(entity) } ?: UserState.Unset
    }

    /**
     * Temporarily unset the selected server to be able to connect to a different one
     */
    fun resetServer() {
        _serverState.value = ServerState.Unset
        _userState.value = UserState.Unset
    }
}

sealed class ServerState {
    open val server: ServerEntity? = null

    object Pending : ServerState()
    object Unset : ServerState()
    class Available(override val server: ServerEntity) : ServerState()
}

sealed class UserState {
    open val user: UserEntity? = null

    object Pending : UserState()
    object Unset : UserState()
    class Available(override val user: UserEntity) : UserState()
}
