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

    private suspend fun ensureDefaultServer() {
        val saved = apiClientController.loadSavedServer()
        if (saved == null) {
            apiClientController.setupServer(EvKinoHelper.DEFAULT_SERVER_URL)
        }
        refreshServer()
        refreshUser()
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
        if (!wasAlreadyAvailable && target.authCode != null) {
            initializedFromIntent = true
        }

        viewModelScope.launch {
            if (target.authCode != null) {
                val redeemed = EvKinoHelper.redeemCode(target.authCode)
                if (redeemed != null) {
                    pendingCredentialsJson = redeemed.credentialsJson
                    pendingItemId = target.itemId
                    pendingServerId = redeemed.serverId
                    apiClientController.setupServer(redeemed.serverUrl)
                    val savedSrv = apiClientController.loadSavedServer()
                    val userUuid = redeemed.userId.toUUIDOrNull()
                    if (savedSrv != null && userUuid != null) {
                        apiClientController.setupUser(savedSrv.id, userUuid, redeemed.accessToken)
                    }
                    refreshServer()
                    refreshUser()
                    if (wasAlreadyAvailable) {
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

            // No auth code (or expired code) -> still ensure server & navigate to item!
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
