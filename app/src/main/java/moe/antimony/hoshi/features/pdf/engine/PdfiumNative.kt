package moe.antimony.hoshi.features.pdf.engine

/** PDFium functions the pdfiumandroid binding leaves out. Handles come from it, calls need [PdfiumLock]. */
internal object PdfiumNative {
    init {
        System.loadLibrary("hoshipdf_jni")
    }

    /** False when the loaded PDFium lacks a function this needs. */
    external fun isReady(): Boolean
    external fun pageGeometry(page: Long): FloatArray?
    external fun pageImages(page: Long): FloatArray?
    external fun textCodePoints(textPage: Long): IntArray?
    external fun textGeometry(textPage: Long): FloatArray?
}
