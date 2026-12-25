package moe.antimony.hoshi.features.pdf.ocr

import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sasayaki.transcription.SasayakiModelFile

internal enum class OcrModelPack(val id: String, val titleRes: Int) {
    Standard("ppocrv6-small", R.string.ocr_model_standard),

    /** The standard detector with a recognizer fine-tuned on manga, for books marked as manga. */
    Manga("ppocrv6-manga", R.string.ocr_model_manga),
    ;

    val dictionaryAsset: String get() = "ocr/ppocrv6-dict.txt"
    val paramsAsset: String get() = "ocr/$id-params.json"

    /** Stored with recognized pages. Raise the revision when models or their parameters change. */
    val engineIdentifier: String get() = "$id-1"
}

/** Downloads are pinned to a commit and verified, so they can't change underneath the app. */
internal object OcrModelManifest {
    private val detector = SasayakiModelFile(
        name = "ppocrv6-small-det.onnx",
        url = "https://huggingface.co/PaddlePaddle/PP-OCRv6_small_det_onnx/resolve/28fe5895c24fd108c19eb3e8479f4ab385fbfc62/inference.onnx",
        bytes = 9_880_512,
        sha256 = "d73e0058b7a8086bbd57f3d10b8bcd4ff95363f67e06e2762b5e814fe9c9410e",
    )
    private val standard = OcrPackFiles(
        detector,
        SasayakiModelFile(
            name = "ppocrv6-small-rec.onnx",
            url = "https://huggingface.co/PaddlePaddle/PP-OCRv6_small_rec_onnx/resolve/b8f84f0b80c529de40b4fbb3544b84fa7233a513/inference.onnx",
            bytes = 21_159_378,
            sha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
        ),
    )
    private val manga = OcrPackFiles(
        detector,
        SasayakiModelFile(
            name = "ppocrv6-manga-rec.onnx",
            url = "https://huggingface.co/Kellenok/PP-OCRv6_manga/resolve/d090c421598eadd2e179ad62c29ff0767492072c/rec/manga_rec_v0.2.onnx",
            bytes = 21_167_540,
            sha256 = "de12c84c63e62c80339e882e675983d886670dcb6f0147e1ed041afd6fa81888",
        ),
    )

    fun files(pack: OcrModelPack): OcrPackFiles = when (pack) {
        OcrModelPack.Standard -> standard
        OcrModelPack.Manga -> manga
    }
}

/** Packs share a file when they list the same descriptor. */
internal data class OcrPackFiles(val detector: SasayakiModelFile, val recognizer: SasayakiModelFile) {
    val all: List<SasayakiModelFile> get() = listOf(detector, recognizer)
    val bytes: Long get() = all.sumOf { it.bytes }
}
