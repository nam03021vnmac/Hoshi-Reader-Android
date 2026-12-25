package moe.antimony.hoshi.dictionary

import de.manhhao.hoshi.LookupOptions
import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.KanjiResult
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.read
import kotlin.concurrent.write
import moe.antimony.hoshi.content.ContentLanguageProfile

@Singleton
internal class DictionaryLookupQueryService @Inject constructor(
    private val nativeBridge: DictionaryNativeBridge,
) {
    private val rebuildLock = Any()
    private val queryLock = ReentrantReadWriteLock()
    private var currentSession: Long? = null
    private var currentLanguageId = ContentLanguageProfile.Default.dictionaryLanguageId
    private var currentStyles: Lazy<Map<String, String>> = lazyOf(emptyMap())

    fun independentSession() = DictionaryLookupQueryService(nativeBridge)

    fun release() = synchronized(rebuildLock) {
        val previous = queryLock.write {
            val session = currentSession
            currentSession = null
            currentStyles = lazyOf(emptyMap())
            session
        }
        previous?.let(nativeBridge::destroyLookupObject)
    }

    fun rebuild(
        termDictionaries: List<File>,
        frequencyDictionaries: List<File>,
        pitchDictionaries: List<File>,
        kanjiDictionaries: List<File> = emptyList(),
        dictionaryLanguageId: String = ContentLanguageProfile.Default.dictionaryLanguageId,
    ) {
        synchronized(rebuildLock) {
            val nextSession = nativeBridge.createLookupObject(dictionaryLanguageId)
            var committed = false
            try {
                nativeBridge.rebuildQuery(
                    session = nextSession,
                    termPaths = termDictionaries.toAbsolutePathArray(),
                    freqPaths = frequencyDictionaries.toAbsolutePathArray(),
                    pitchPaths = pitchDictionaries.toAbsolutePathArray(),
                    kanjiPaths = kanjiDictionaries.toAbsolutePathArray(),
                )
                val previousSession = queryLock.write {
                    val previous = currentSession
                    currentSession = nextSession
                    currentLanguageId = dictionaryLanguageId
                    currentStyles = lazy { nativeBridge.getStyles(nextSession).associate { it.dictName to it.styles } }
                    committed = true
                    previous
                }
                previousSession?.let(nativeBridge::destroyLookupObject)
            } finally {
                if (!committed) {
                    nativeBridge.destroyLookupObject(nextSession)
                }
            }
        }
    }

    fun lookup(text: String, maxResults: Int = 16, scanLength: Int = 16, options: LookupOptions = LookupOptions()): List<LookupResult> =
        queryLock.read {
            val session = currentSession ?: return@read emptyList()
            val lookupText = { value: String -> nativeBridge.lookup(session, value, maxResults, scanLength, options) }
            val written = lookupText(text)
            // The English session folds case natively. The others match headwords exactly.
            if (currentLanguageId == ContentLanguageProfile.EnglishLanguageId) return@read written
            val variants = lookupCaseVariants(text, scanLength)
            if (variants.isEmpty()) written
            else mergeCaseVariantResults(text, written, variants.map(lookupText), maxResults)
        }

    fun queryKanji(kanji: String): KanjiResult =
        queryLock.read {
            currentSession?.let { session -> nativeBridge.queryKanji(session, kanji) }
                ?: KanjiResult(kanji, emptyArray())
        }

    fun getStyles(): Map<String, String> = queryLock.read { currentStyles.value }

    fun getMediaFile(dictionary: String, path: String): ByteArray? =
        queryLock.read {
            currentSession?.let { session ->
                nativeBridge.getMediaFile(session, dictionary, path)
            }
        }

    private fun List<File>.toAbsolutePathArray(): Array<String> =
        map { it.absolutePath }.toTypedArray()
}

/** "The" gives "the". "READING" gives "reading" and "Reading". Code points map one to one. */
internal fun lookupCaseVariants(text: String, scanLength: Int): List<String> {
    val codePoints = text.codePoints().limit(scanLength.coerceAtLeast(0).toLong()).toArray()
    val lowercase = codePoints.map(Character::toLowerCase)
    if (lowercase == codePoints.asList()) return emptyList()
    val rest = text.substring(text.offsetByCodePoints(0, codePoints.size))
    fun string(values: List<Int>) = buildString { values.forEach(::appendCodePoint); append(rest) }
    return listOf(string(lowercase), string(codePoints.take(1) + lowercase.drop(1))).distinct() - text
}

/**
 * Longest match first. Equal lengths keep the native order, with results for the text as written ahead.
 * Matches show the written text, since callers highlight and display it.
 */
internal fun mergeCaseVariantResults(
    text: String,
    written: List<LookupResult>,
    variants: List<List<LookupResult>>,
    maxResults: Int,
): List<LookupResult> {
    fun LookupResult.length() = matched.codePointCount(0, matched.length)
    val merged = LinkedHashMap<Pair<String, String>, LookupResult>()
    written.forEach { result -> merged.putIfAbsent(result.term.expression to result.term.reading, result) }
    variants.asSequence().flatten().forEach { result ->
        val key = result.term.expression to result.term.reading
        val existing = merged[key]
        if (existing == null || result.length() > existing.length()) {
            merged[key] = LookupResult(
                matched = text.substring(0, text.offsetByCodePoints(0, result.length())),
                term = result.term,
                traceCandidates = result.traceCandidates,
            )
        }
    }
    return merged.values.sortedByDescending { it.length() }.take(maxResults.coerceAtLeast(0))
}
