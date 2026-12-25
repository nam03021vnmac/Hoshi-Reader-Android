package moe.antimony.hoshi.features.audiobookshelf

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.di.ApplicationScope
import moe.antimony.hoshi.ui.UiText
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

internal enum class AbsSignInState { Loading, SignedOut, Expired, SignedIn }

internal data class AbsSession(
    val state: AbsSignInState = AbsSignInState.Loading,
    val serverUrl: String? = null,
    val username: String? = null,
    val userType: String? = null,
    val canDownload: Boolean = false,
    val canUpload: Boolean = false,
    val serverVersion: String? = null,
    val bookLibraryCount: Int? = null,
    val refreshing: Boolean = false,
    val infoError: UiText? = null,
) {
    val signedIn: Boolean get() = state == AbsSignInState.SignedIn
    val isAdmin: Boolean get() = userType == "root" || userType == "admin"
}

internal interface AbsTokenCipher {
    fun encrypt(value: String): String
    /** Null when it can't be read, for example because the key is gone. */
    fun decrypt(value: String): String?
}

/** The Keystore key never leaves this device; the stored session holds ciphertext only. */
internal class KeystoreAbsTokenCipher @Inject constructor() : AbsTokenCipher {
    @Synchronized
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(Alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(Alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }

    override fun encrypt(value: String): String = try {
        val cipher = Cipher.getInstance(Transformation)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(value.toByteArray()))
    } catch (_: GeneralSecurityException) {
        throw AbsException.Rule(R.string.abs_error_token_storage)
    } catch (_: ProviderException) {
        throw AbsException.Rule(R.string.abs_error_token_storage)
    }

    override fun decrypt(value: String): String? = try {
        val bytes = Base64.getDecoder().decode(value)
        val cipher = Cipher.getInstance(Transformation)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IvBytes))
        cipher.doFinal(bytes, IvBytes, bytes.size - IvBytes).toString(Charsets.UTF_8)
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: ProviderException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        const val Alias = "hoshi.audiobookshelf.tokens"
        const val Transformation = "AES/GCM/NoPadding"
        const val IvBytes = 12
    }
}

/**
 * The one Audiobookshelf session. [client] is the only way to a signed-in connection; results of a
 * client that is no longer current are ignored.
 */
@Singleton
internal class AbsAuthRepository internal constructor(
    private val store: AbsSessionStore,
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
) {
    @Inject constructor(store: AbsSessionStore, @ApplicationScope scope: CoroutineScope) : this(store, OkHttpClient(), scope)

    private val lock = Mutex()
    private var current: AbsClient? = null
    private var loaded = false
    private val _session = MutableStateFlow(AbsSession())
    val session: StateFlow<AbsSession> = _session.asStateFlow()

    init {
        scope.launch { lock.withLock { load() } }
    }

    suspend fun client(): AbsClient = lock.withLock {
        load()
        current ?: throw if (_session.value.state == AbsSignInState.Expired) AbsException.SessionExpired() else AbsException.NotSignedIn()
    }

    suspend fun connect(serverUrl: String, username: String, password: String) {
        val url = AbsServerUrl.parse(serverUrl) ?: throw AbsException.InvalidServerUrl()
        val client = newClient(url, null)
        val status = client.status()
        if (!status.isInit) throw AbsException.ServerNotInitialized()
        if (status.authMethods != null && "local" !in status.authMethods) throw AbsException.LocalLoginDisabled()
        val (user, tokens) = client.login(username, password)
        lock.withLock {
            load()
            val session = AbsSession(
                state = AbsSignInState.SignedIn,
                serverUrl = url.toString().trimEnd('/'),
                serverVersion = status.serverVersion,
            ).with(user)
            store.save(session, tokens)
            current = client
            _session.value = session
        }
        refreshInfo()
    }

    /** Reloads the server version, the account's role and permissions, and the library count. */
    suspend fun refreshInfo() {
        val client = try {
            client()
        } catch (_: AbsException) {
            return
        }
        _session.update { it.copy(refreshing = true) }
        try {
            val status = client.status()
            val user = client.me()
            val libraries = client.libraries()
            lock.withLock {
                if (current !== client) return
                val session = _session.value.with(user).copy(
                    serverVersion = status.serverVersion,
                    bookLibraryCount = libraries.count(AbsLibrary::isBookLibrary),
                    infoError = null,
                )
                store.saveAccount(session)
                _session.value = session
            }
        } catch (error: AbsException) {
            lock.withLock { if (current === client) _session.update { it.copy(infoError = error.absMessage()) } }
        } finally {
            _session.update { it.copy(refreshing = false) }
        }
    }

    /** Throws, still signed in, when the stored tokens can't be removed. */
    suspend fun signOut() {
        val client = lock.withLock {
            load()
            store.clear()
            _session.value = AbsSession(AbsSignInState.SignedOut)
            current.also { current = null }
        }
        client?.logout()
    }

    private suspend fun load() {
        if (loaded) return
        val (session, tokens) = store.read()
        val url = session.serverUrl?.let(AbsServerUrl::parse)
        if (session.signedIn && url != null && tokens != null) {
            current = newClient(url, tokens)
            _session.value = session
        } else {
            _session.value = session.expiredOrSignedOut()
        }
        loaded = true
    }

    private fun newClient(url: HttpUrl, tokens: AbsTokens?) = AbsClient(url, tokens, http, scope, ::handleTokens)

    private suspend fun handleTokens(client: AbsClient, tokens: AbsTokens?) = lock.withLock {
        if (current !== client) return@withLock
        if (tokens != null) {
            try {
                store.saveTokens(tokens)
            } catch (_: AbsException) {
                // The old pair is spent either way. The new one works until the process ends.
            }
        } else {
            // The server and name stay, so signing in again is quick.
            try {
                store.clearTokens()
            } catch (_: AbsException) {
                // The server refuses the stored pair again after a restart.
            }
            current = null
            _session.update { it.expiredOrSignedOut() }
        }
    }

    private fun AbsSession.expiredOrSignedOut() = AbsSession(
        state = if (signedIn || state == AbsSignInState.Expired) AbsSignInState.Expired else AbsSignInState.SignedOut,
        serverUrl = serverUrl,
        username = username,
    )

    private fun AbsSession.with(user: AbsUser) = copy(
        username = user.username,
        userType = user.type,
        canDownload = user.canDownload,
        canUpload = user.canUpload,
    )
}

/** The session on disk. It lives in the no-backup directory: another device couldn't read its tokens. */
internal class AbsSessionStore(private val data: DataStore<Preferences>, private val cipher: AbsTokenCipher) {
    suspend fun read(): Pair<AbsSession, AbsTokens?> {
        val saved = try {
            data.data.first()
        } catch (_: IOException) {
            emptyPreferences()
        }
        val server = saved[Server]
        val session = AbsSession(
            // Tokens cleared by an expired session leave the server behind.
            state = when {
                server == null -> AbsSignInState.SignedOut
                saved[Access] == null -> AbsSignInState.Expired
                else -> AbsSignInState.SignedIn
            },
            serverUrl = server,
            username = saved[Username],
            userType = saved[UserType],
            canDownload = saved[CanDownload] ?: false,
            canUpload = saved[CanUpload] ?: false,
            serverVersion = saved[Version],
        )
        val tokens = withContext(Dispatchers.IO) {
            val access = saved[Access]?.let(cipher::decrypt)
            val refresh = saved[Refresh]?.let(cipher::decrypt)
            if (access != null && refresh != null) AbsTokens(access, refresh) else null
        }
        return session to tokens
    }

    suspend fun save(session: AbsSession, tokens: AbsTokens) = write(tokens) {
        it.clear()
        it[Server] = checkNotNull(session.serverUrl)
        it.putAccount(session)
    }

    suspend fun saveTokens(tokens: AbsTokens) = write(tokens) {}

    suspend fun saveAccount(session: AbsSession) {
        edit { it.putAccount(session) }
    }

    suspend fun clearTokens() {
        edit {
            it.remove(Access)
            it.remove(Refresh)
        }
    }

    suspend fun clear() {
        edit { it.clear() }
    }

    private suspend fun edit(change: (MutablePreferences) -> Unit) {
        try {
            data.edit(change)
        } catch (_: IOException) {
            throw AbsException.Rule(R.string.abs_error_token_storage)
        }
    }

    private suspend fun write(
        tokens: AbsTokens,
        change: (MutablePreferences) -> Unit,
    ) {
        val (access, refresh) = withContext(Dispatchers.IO) { cipher.encrypt(tokens.access) to cipher.encrypt(tokens.refresh) }
        edit {
            change(it)
            it[Access] = access
            it[Refresh] = refresh
        }
    }

    private fun MutablePreferences.putAccount(session: AbsSession) {
        session.username?.let { set(Username, it) }
        session.userType?.let { set(UserType, it) }
        session.serverVersion?.let { set(Version, it) }
        set(CanDownload, session.canDownload)
        set(CanUpload, session.canUpload)
    }

    private companion object {
        val Server = stringPreferencesKey("server_url")
        val Username = stringPreferencesKey("username")
        val UserType = stringPreferencesKey("user_type")
        val Version = stringPreferencesKey("server_version")
        val CanDownload = booleanPreferencesKey("can_download")
        val CanUpload = booleanPreferencesKey("can_upload")
        val Access = stringPreferencesKey("access_token")
        val Refresh = stringPreferencesKey("refresh_token")
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal object AbsSessionModule {
    @Provides
    @Singleton
    fun sessionStore(@ApplicationContext context: Context, cipher: KeystoreAbsTokenCipher): AbsSessionStore = AbsSessionStore(
        PreferenceDataStoreFactory.create(ReplaceFileCorruptionHandler { emptyPreferences() }) { context.noBackupFilesDir.resolve("audiobookshelf.preferences_pb") },
        cipher,
    )
}
