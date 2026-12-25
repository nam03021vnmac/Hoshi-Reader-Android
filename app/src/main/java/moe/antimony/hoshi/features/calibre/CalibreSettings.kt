package moe.antimony.hoshi.features.calibre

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
import moe.antimony.hoshi.features.audiobookshelf.AbsServerUrl
import okhttp3.OkHttpClient

internal interface CalibrePasswordCipher {
    /** The ciphertext can only be read again together with the same [server]. */
    fun encrypt(password: String, server: String): String
    fun decrypt(value: String, server: String): String?
}

/** The Keystore key never leaves this device. */
internal class KeystoreCalibrePasswordCipher @Inject constructor() : CalibrePasswordCipher {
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

    override fun encrypt(password: String, server: String): String = try {
        val cipher = Cipher.getInstance(Transformation)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(server.toByteArray())
        Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(password.toByteArray()))
    } catch (_: GeneralSecurityException) {
        throw CalibreException.Rule(R.string.calibre_error_settings_storage)
    } catch (_: ProviderException) {
        throw CalibreException.Rule(R.string.calibre_error_settings_storage)
    }

    override fun decrypt(value: String, server: String): String? = try {
        val bytes = Base64.getDecoder().decode(value)
        val cipher = Cipher.getInstance(Transformation)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IvBytes))
        cipher.updateAAD(server.toByteArray())
        cipher.doFinal(bytes, IvBytes, bytes.size - IvBytes).toString(Charsets.UTF_8)
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: ProviderException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        const val Alias = "hoshi.calibre.password"
        const val Transformation = "AES/GCM/NoPadding"
        const val IvBytes = 12
    }
}

/** The library the browser shows. It holds no password. */
internal data class CalibreConnection(val serverUrl: String, val library: CalibreLibrary, val username: String? = null)

internal enum class CalibreTab { Books, Series }

internal data class CalibreBrowserSettings(
    val tab: CalibreTab = CalibreTab.Books,
    val sort: CalibreSort = CalibreSort.Added,
    val descending: Boolean = true,
    val supportedOnly: Boolean = true,
    val tag: String? = null,
    val language: String? = null,
) {
    /** Picking the current sort again turns it around. */
    fun picked(sort: CalibreSort): CalibreBrowserSettings =
        if (sort == this.sort) copy(descending = !descending) else copy(sort = sort, descending = sort.startsDescending)
}

internal data class CalibreSettings(
    val loaded: Boolean = false,
    val connection: CalibreConnection? = null,
    val browser: CalibreBrowserSettings = CalibreBrowserSettings(),
    val addToShelf: Boolean = true,
)

/** A server that answered, with the login that worked. */
internal class CalibreProbe(val serverUrl: String, val info: CalibreLibraryInfo, val credential: CalibreCredential?)

/**
 * The one connected library and how the browser shows it. It lives in the no-backup directory: another
 * device couldn't read the password.
 */
@Singleton
internal class CalibreServer internal constructor(
    private val data: DataStore<Preferences>,
    private val cipher: CalibrePasswordCipher,
    private val http: OkHttpClient,
    scope: CoroutineScope,
) {
    @Inject constructor(store: CalibreStore, cipher: KeystoreCalibrePasswordCipher, @ApplicationScope scope: CoroutineScope) :
        this(store.data, cipher, OkHttpClient(), scope)

    private val lock = Mutex()
    private var current: CalibreClient? = null
    private var credential: CalibreCredential? = null
    private val _settings = MutableStateFlow(CalibreSettings())
    val settings: StateFlow<CalibreSettings> = _settings.asStateFlow()

    init {
        scope.launch { load() }
    }

    suspend fun connection(): CalibreConnection? {
        load()
        return _settings.value.connection
    }

    suspend fun client(): CalibreClient {
        load()
        return current ?: throw CalibreException.NotConnected()
    }

    /** For a job from any time: the login goes along only to the server it belongs to. */
    suspend fun client(serverUrl: String, libraryId: String): CalibreClient {
        load()
        val connected = _settings.value.connection
        if (connected?.serverUrl == serverUrl && connected.library.id == libraryId) return client()
        return CalibreClient(url(serverUrl), libraryId, credential.takeIf { connected?.serverUrl == serverUrl }, http)
    }

    /** Asks a server for its libraries. Nothing is stored yet. */
    suspend fun probe(address: String, username: String, password: String): CalibreProbe {
        val url = url(address)
        val login = username.trim().takeIf { it.isNotEmpty() }?.let { CalibreCredential(it, password) }
        val info = CalibreClient(url, null, login, http).libraryInfo()
        return CalibreProbe(url.toString().trimEnd('/'), info, login)
    }

    suspend fun connect(probe: CalibreProbe, library: CalibreLibrary) {
        load()
        val encrypted = probe.credential?.let { login ->
            withContext(Dispatchers.IO) { cipher.encrypt(login.password, probe.serverUrl) }
        }
        lock.withLock {
            edit {
                it.remove(Tag)
                it.remove(Language)
                it[Server] = probe.serverUrl
                it[LibraryId] = library.id
                it[LibraryName] = library.name
                if (encrypted != null) {
                    it[Username] = checkNotNull(probe.credential).username
                    it[Password] = encrypted
                } else {
                    it.remove(Username)
                    it.remove(Password)
                }
            }
            use(CalibreConnection(probe.serverUrl, library, probe.credential?.username), probe.credential)
        }
    }

    /** Forgets the server and its login. Downloaded books and their links stay. */
    suspend fun disconnect() {
        load()
        lock.withLock {
            edit { saved -> listOf(Server, LibraryId, LibraryName, Username, Password, Tag, Language).forEach { saved.remove(it) } }
            use(null, null)
        }
    }

    fun changeBrowser(change: (CalibreBrowserSettings) -> CalibreBrowserSettings) =
        _settings.update { it.copy(browser = change(it.browser)) }

    fun setAddToShelf(value: Boolean) = _settings.update { it.copy(addToShelf = value) }

    /** Stores the last changes of the view. Losing them only means that the browser opens differently. */
    suspend fun saveView() = lock.withLock {
        val settings = _settings.value
        try {
            edit {
                val browser = settings.browser
                it[Tab] = browser.tab.name
                it[Sort] = browser.sort.key
                it[Descending] = browser.descending
                it[SupportedOnly] = browser.supportedOnly
                if (browser.tag != null) it[Tag] = browser.tag else it.remove(Tag)
                if (browser.language != null) it[Language] = browser.language else it.remove(Language)
                it[AddToShelf] = settings.addToShelf
            }
        } catch (_: CalibreException) {
        }
    }

    private suspend fun load() = lock.withLock {
        if (_settings.value.loaded) return@withLock
        val saved = try {
            data.data.first()
        } catch (_: IOException) {
            emptyPreferences()
        }
        val sort = CalibreSort.entries.firstOrNull { it.key == saved[Sort] } ?: CalibreSort.Added
        _settings.value = CalibreSettings(
            browser = CalibreBrowserSettings(
                tab = CalibreTab.entries.firstOrNull { it.name == saved[Tab] } ?: CalibreTab.Books,
                sort = sort,
                descending = saved[Descending] ?: sort.startsDescending,
                supportedOnly = saved[SupportedOnly] ?: true,
                tag = saved[Tag],
                language = saved[Language],
            ),
            addToShelf = saved[AddToShelf] ?: true,
        )
        val server = saved[Server]
        val library = saved[LibraryId]?.let { CalibreLibrary(it, saved[LibraryName] ?: it) }
        val connection = if (server != null && library != null) CalibreConnection(server, library, saved[Username]) else null
        // A password that can't be read any more leaves the server asking for a login.
        val password = saved[Password]?.let { withContext(Dispatchers.IO) { cipher.decrypt(it, server.orEmpty()) } }
        val login = connection?.username?.let { name -> password?.let { CalibreCredential(name, it) } }
        try {
            use(connection, login)
        } catch (_: CalibreException) {
            use(null, null)
        }
        _settings.update { it.copy(loaded = true) }
    }

    private fun use(connection: CalibreConnection?, login: CalibreCredential?) {
        current = connection?.let { CalibreClient(url(it.serverUrl), it.library.id, login, http) }
        credential = login
        _settings.update { settings ->
            // Tags and languages belong to one library.
            val browser = if (settings.loaded) settings.browser.copy(tag = null, language = null) else settings.browser
            settings.copy(connection = connection, browser = browser)
        }
    }

    private fun url(address: String) = AbsServerUrl.parse(address) ?: throw CalibreException.InvalidServerUrl()

    private suspend fun edit(change: (MutablePreferences) -> Unit) {
        try {
            data.edit(change)
        } catch (_: IOException) {
            throw CalibreException.Rule(R.string.calibre_error_settings_storage)
        }
    }

    private companion object {
        val Server = stringPreferencesKey("server_url")
        val LibraryId = stringPreferencesKey("library_id")
        val LibraryName = stringPreferencesKey("library_name")
        val Username = stringPreferencesKey("username")
        val Password = stringPreferencesKey("password")
        val Tab = stringPreferencesKey("tab")
        val Sort = stringPreferencesKey("sort")
        val Descending = booleanPreferencesKey("descending")
        val SupportedOnly = booleanPreferencesKey("supported_only")
        val Tag = stringPreferencesKey("tag")
        val Language = stringPreferencesKey("language")
        val AddToShelf = booleanPreferencesKey("series_add_to_shelf")
    }
}

/** Names the store, so that the graph has no unqualified `DataStore`. */
internal class CalibreStore(val data: DataStore<Preferences>)

@Module
@InstallIn(SingletonComponent::class)
internal object CalibreStoreModule {
    @Provides
    @Singleton
    fun store(@ApplicationContext context: Context): CalibreStore = CalibreStore(
        PreferenceDataStoreFactory.create(ReplaceFileCorruptionHandler { emptyPreferences() }) {
            context.noBackupFilesDir.resolve("calibre.preferences_pb")
        },
    )
}
