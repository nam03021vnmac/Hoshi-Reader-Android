package moe.antimony.hoshi.features.calibre

/** What downloading the missing volumes of a series means. */
internal data class CalibreSeriesPlan(
    /** In the order given, which is the reading order. */
    val requests: List<CalibreRequest> = emptyList(),
    /** Folders of the volumes that are here. */
    val present: List<String> = emptyList(),
    /** Missing volumes without a PDF or EPUB. */
    val unsupported: Int = 0,
    /** Missing volumes that are queued or running already. */
    val running: Int = 0,
) {
    val bytes: Long get() = requests.sumOf { (book, format) -> book.size(format) ?: 0 }

    companion object {
        fun of(books: List<CalibreBook>, index: CalibreLocalIndex, jobs: Map<String, CalibreJob>): CalibreSeriesPlan {
            val requests = mutableListOf<CalibreRequest>()
            val present = mutableListOf<String>()
            var unsupported = 0
            var running = 0
            for (book in books) {
                val local = index.find(book)
                val format = book.preferred
                when {
                    local != null -> present += local.folder
                    format == null -> unsupported += 1
                    jobs[book.uuid]?.active == true -> running += 1
                    else -> requests += CalibreRequest(book, format)
                }
            }
            return CalibreSeriesPlan(requests, present, unsupported, running)
        }
    }
}
