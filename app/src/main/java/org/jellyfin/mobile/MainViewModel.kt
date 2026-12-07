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

    @Volatile
    private var pendingCredentialsJson: String? = null

    @Volatile
    private var pendingItemId: String? = null

    @Volatile
    private var pendingServerId: String? = null

    @Volatile
    private var initializedFromIntent = false

    init {
        viewModelScope.launch {
            if (!initializedFromIntent) {
                ensureDefaultServer()
            }
        }
    }

    /**
     * Switch active server URL while preserving the saved Room user/token and preparing
     * WebView localStorage credentials for the new origin (so LAN <-> CrazeDNS never logs out).
     */
    private suspend fun switchServerPreservingUser(targetUrl: String) {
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
        switchServerPreservingUser(bestUrl)
    }

    /**
     * Automatic fallback from LAN URL to CrazeDNS public URL when leaving home Wi-Fi (e.g. Wi-Fi -> 4G).
     */
    fun fallbackToPublicServer() {
        viewModelScope.launch {
            Timber.i("EvKino: LAN unreachable, falling back to %s", EvKinoHelper.DEFAULT_SERVER_URL)
            switchServerPreservingUser(EvKinoHelper.DEFAULT_SERVER_URL)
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
        val wasAlreadyAvailable = _serverState.value is ServerState.Available
        val prevHost = _serverState.value.server?.hostname?.trim()?.trimEnd('/')
        if (!wasAlreadyAvailable && target.authCode != null) {
            initializedFromIntent = true
        }

        viewModelScope.launch {
            if (target.authCode != null) {
                val redeemed = EvKinoHelper.redeemCode(target.authCode)
                if (redeemed != null) {
                    val bestUrl = EvKinoHelper.resolveBestServerUrl().ifBlank { redeemed.serverUrl }
                    pendingCredentialsJson = EvKinoHelper.buildCredentialsJson(
                        serverUrl = bestUrl,
                        serverId = redeemed.serverId,
                        userId = redeemed.userId,
                        accessToken = redeemed.accessToken,
                    )
                    pendingItemId = target.itemId
                    pendingServerId = redeemed.serverId
                    apiClientController.setupServer(bestUrl)
                    val savedSrv = apiClientController.loadSavedServer()
                    val userUuid = redeemed.userId.toUUIDOrNull()
                    if (savedSrv != null && userUuid != null) {
                        apiClientController.setupUser(savedSrv.id, userUuid, redeemed.accessToken)
                    }
                    refreshServer()
                    refreshUser()
                    // Only push warm-start event if WebViewFragment wasn't replaced due to server switch
                    if (wasAlreadyAvailable && prevHost.equals(bestUrl.trimEnd('/'), ignoreCase = true)) {
                        _deepLinkEvents.tryEmit(
                            DeepLinkAction(
                                reloadWithCreds = true,
                                itemId = target.itemId,
                                serverId = redeemed.serverId,
                            ),
                        )
                    }
                    return@launch
                }
            }

            // No auth code (or expired code) -> still ensure best server & navigate to item!
            if (target.itemId != null) {
                pendingItemId = target.itemId
                pendingServerId = target.serverId
            }
            if (!wasAlreadyAvailable) {
                ensureDefaultServer()
            } else if (target.itemId != null) {
                _deepLinkEvents.tryEmit(
                    DeepLinkAction(
                        reloadWithCreds = false,
                        itemId = target.itemId,
                        serverId = target.serverId,
                    ),
                )
            }
        }
    }

    suspend fun switchServer(hostname: String) {
        apiClientController.setupServer(hostname)
        refreshServer()
        refreshUser()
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
