package moe.antimony.hoshi.features.audiobookshelf

import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sasayaki.SasayakiSrt
import moe.antimony.hoshi.importing.ImportFileType
import moe.antimony.hoshi.ui.UiText

internal sealed interface AbsPart {
    data class Available(val file: AbsFile) : AbsPart
    data class Unsupported(val reason: UiText) : AbsPart
    data object Missing : AbsPart

    val available: AbsFile? get() = (this as? Available)?.file
}

/** What can be downloaded from an item. */
internal data class AbsEligibility(val ebook: AbsPart, val audio: AbsPart, val srt: AbsPart) {
    /** The audio and subtitles [local] lacks. Both the button and the download plan go by this. */
    fun missingMedia(local: AbsLocalBook?): Pair<AbsFile?, AbsFile?> = Pair(
        audio.available.takeUnless { local?.hasAudio == true },
        srt.available.takeUnless { local?.hasMatch == true },
    )

    fun action(local: AbsLocalBook?): AbsItemAction? {
        if (local == null || !local.hasEbook) return if (ebook.available != null) AbsItemAction.Download else null
        val (audio, srt) = missingMedia(local)
        return if (audio != null || srt != null) AbsItemAction.GetMissing else AbsItemAction.Open
    }

    companion object {
        const val EbookFormat = "epub"
        /** What the player and Sasayaki's own importer take. */
        val AudioExtensions: Set<String> = ImportFileType.SasayakiAudiobook.extensions.toSet()

        /** An `.srt` named after the server's title, then after [localTitle], wins over a newer one. */
        fun of(item: AbsItemDetail, localTitle: String? = null) = AbsEligibility(
            ebook = ebook(item),
            audio = audio(item.audioFiles),
            srt = srt(item.libraryFiles, listOfNotNull(item.title, localTitle)),
        )

        /** Only the primary ebook counts: the list can't see supplementary ones, so it couldn't show them. */
        private fun ebook(item: AbsItemDetail): AbsPart {
            val file = item.ebook ?: return AbsPart.Missing
            if (item.ebookFormat == EbookFormat) return file.downloadable()
            val supplementaryEpub = item.libraryFiles.any { it.fileType == "ebook" && it.isSupplementary && it.ext == EbookFormat }
            return AbsPart.Unsupported(
                if (supplementaryEpub) {
                    UiText.Resource(R.string.abs_ebook_supplementary)
                } else {
                    UiText.Resource(R.string.abs_ebook_unsupported_format, formatName(item.ebookFormat))
                },
            )
        }

        private fun audio(files: List<AbsFile>): AbsPart {
            val file = files.firstOrNull() ?: return AbsPart.Missing
            return when {
                files.size > 1 -> AbsPart.Unsupported(UiText.Resource(R.string.abs_audio_multiple_format, files.size))
                file.ext !in AudioExtensions -> AbsPart.Unsupported(
                    UiText.Resource(R.string.abs_audio_unsupported_format, formatName(file.ext)),
                )
                else -> file.downloadable()
            }
        }

        private fun srt(files: List<AbsFile>, titles: List<String>): AbsPart {
            val candidates = files.filter { it.ext == "srt" }
            val file = titles.firstNotNullOfOrNull { title -> candidates.firstOrNull { it.name == serverSrtName(title) } }
                ?: candidates.maxByOrNull(AbsFile::mtimeMs)
            return file?.downloadable() ?: AbsPart.Missing
        }

        /** The server sanitises the name of every upload. */
        fun serverSrtName(title: String): String = SasayakiSrt.fileName(title).let { AbsUploadPath.sanitize(it) ?: it }

        private fun formatName(extension: String?): Any = extension?.uppercase() ?: UiText.Resource(R.string.abs_unknown_format)

        private fun AbsFile.downloadable(): AbsPart =
            if (ino == null) AbsPart.Unsupported(UiText.Resource(R.string.abs_file_without_id)) else AbsPart.Available(this)
    }
}

internal enum class AbsItemAction { Download, GetMissing, Open }
