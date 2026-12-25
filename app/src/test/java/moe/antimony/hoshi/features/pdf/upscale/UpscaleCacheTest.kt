package moe.antimony.hoshi.features.pdf.upscale

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpscaleCacheTest {
    @get:Rule val folder = TemporaryFolder()

    private var time = 1_700_000_000_000

    private fun cache(model: String = "model-1", maxBytes: Long = 1000) =
        UpscaleCache(folder.root.resolve("pages"), model, maxBytes) { time.also { time += 10_000 } }

    private fun key(page: Int, document: String = "book:1:2", size: Int = 1200) = UpscalePageKey(document, page, size)

    @Test fun keepsPagesApartByDocumentPageSizeAndModel() {
        val cache = cache()
        cache.store(key(1)) { it.write(byteArrayOf(1, 2, 3)) }
        assertArrayEquals(byteArrayOf(1, 2, 3), cache.find(key(1))?.readBytes())
        assertNull(cache.find(key(2)))
        assertNull(cache.find(key(1, document = "book:1:3")))
        assertNull(cache.find(key(1, size = 1000)))
        assertNull(cache(model = "model-2").find(key(1)))
        assertNotNull(cache().find(key(1)))
    }

    @Test fun removesTheLeastRecentlyUsedPagesFirst() {
        val cache = cache(maxBytes = 1000)
        for (page in 1..3) cache.store(key(page, document = "book$page")) { it.write(ByteArray(300)) }
        cache.find(key(1, document = "book1"))
        cache.store(key(4)) { it.write(ByteArray(300)) }
        assertEquals(900, cache.totalBytes())
        assertNull(cache.find(key(2, document = "book2")))
        assertNotNull(cache.find(key(1, document = "book1")))
        assertNotNull(cache.find(key(3, document = "book3")))
        assertNotNull(cache.find(key(4)))
        assertEquals(3, folder.root.resolve("pages").list()?.size)
    }

    @Test fun keepsAPageLargerThanTheLimitUntilTheNextOne() {
        val cache = cache(maxBytes = 100)
        assertNotNull(cache.store(key(1)) { it.write(ByteArray(300)) })
        assertNotNull(cache.find(key(1)))
        cache.store(key(2)) { it.write(ByteArray(50)) }
        assertNull(cache.find(key(1)))
    }

    @Test fun failedWritesLeaveNothingBehind() {
        val cache = cache()
        assertNull(cache.store(key(1)) { output -> output.write(ByteArray(10)); throw IOException("full") })
        assertNull(cache.find(key(1)))
        assertEquals(0, cache.totalBytes())
    }

    @Test fun removesOneDocument() {
        val cache = cache()
        cache.store(key(1)) { it.write(1) }
        cache.store(key(1, document = "other")) { it.write(1) }
        cache.removeDocument("book:1:2")
        assertNull(cache.find(key(1)))
        assertNotNull(cache.find(key(1, document = "other")))
        cache.clear()
        assertEquals(0, cache.totalBytes())
    }
}
