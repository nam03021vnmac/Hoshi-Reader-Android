package moe.antimony.hoshi.features.pdf.reader

import moe.antimony.hoshi.features.pdf.engine.PdfOutlineEntry
import moe.antimony.hoshi.features.pdf.engine.PdfPageSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfViewportTest {
    private val pages = List(5) { PdfPageSize(400f, 600f) }

    private fun paged(rightToLeft: Boolean = true, sizes: List<PdfPageSize> = pages, page: Int = 0) =
        PdfViewport(sizes, PdfPageMode.Paged, rightToLeft, gap = 10.0, initialPage = page).apply { resize(1000, 2000) }

    private fun continuous(page: Int = 0) =
        PdfViewport(pages, PdfPageMode.Continuous, true, gap = 10.0, initialPage = page).apply { resize(1000, 2000) }

    @Test fun aPageIsFittedAndCentered() {
        val page = paged().visiblePages().single()
        assertEquals(PdfPlacedPage(0, 0.0, 250.0, 1000.0, 1500.0), page)
        val wide = paged(sizes = listOf(PdfPageSize(100f, 400f))).visiblePages().single()
        assertEquals(PdfPlacedPage(0, 250.0, 0.0, 500.0, 2000.0), wide)
    }

    @Test fun doubleTapFillsTheViewAndGoesBack() {
        val viewport = paged()
        viewport.moveTo(viewport.doubleTapTarget(100.0, 1000.0))
        val zoomed = viewport.visiblePages().single()
        assertEquals(2000.0, zoomed.height, 0.01)
        assertEquals(0.0, zoomed.top, 0.01)
        assertTrue(zoomed.left <= 0 && zoomed.right >= 1000)
        viewport.moveTo(viewport.doubleTapTarget(900.0, 10.0))
        assertEquals(1.0, viewport.camera.zoom, 0.0)
        assertEquals(PdfPlacedPage(0, 0.0, 250.0, 1000.0, 1500.0), viewport.visiblePages().single())
        // A page that already fills the view gets twice as large
        val filling = paged(sizes = listOf(PdfPageSize(500f, 1000f)))
        assertEquals(2.0, filling.doubleTapTarget(500.0, 1000.0).zoom, 0.0)
    }

    @Test fun aZoomKeepsTheTappedPointInPlaceAllTheWay() {
        val viewport = continuous(page = 2)
        val start = viewport.camera
        val target = viewport.doubleTapTarget(300.0, 900.0)
        fun under() = (300 - viewport.camera.x) / viewport.camera.zoom to (900 - viewport.camera.y) / viewport.camera.zoom
        val point = under()
        val zooms = (0..10).map { step ->
            viewport.glide(start, target, step / 10.0)
            assertEquals(point.first, under().first, 0.001)
            assertEquals(point.second, under().second, 0.001)
            assertTrue(viewport.isInPlace)
            viewport.camera.zoom
        }
        assertEquals(start.zoom, zooms.first(), 0.0)
        assertEquals(target.zoom, zooms.last(), 0.001)
        zooms.zipWithNext { a, b -> assertEquals("The scale grows evenly", zooms[1] / zooms[0], b / a, 0.001) }
    }

    @Test fun zoomingOutFromAnEdgeGoesStraightToTheWholePage() {
        val viewport = paged()
        viewport.moveTo(viewport.zoomed(5.0, 0.0, 0.0))
        val start = viewport.camera
        val target = viewport.doubleTapTarget(0.0, 0.0)
        val corners = (0..10).map { step ->
            viewport.glide(start, target, step / 10.0)
            viewport.visiblePages().single().let { it.width to it.top }
        }
        // The top moves in step with the size instead of waiting at the edge and catching up at the end
        val slope = (corners.last().second - corners.first().second) / (corners.last().first - corners.first().first)
        corners.forEach { (width, top) -> assertEquals(corners.first().second + (width - corners.first().first) * slope, top, 0.001) }
        viewport.glide(start, target, 0.6)
        assertFalse("Past the edge, where it can't stay", viewport.isInPlace)
        viewport.moveTo(target)
        assertTrue(viewport.isInPlace)
    }

    @Test fun aZoomedPageNeverLeavesItsEdges() {
        val viewport = paged()
        viewport.moveTo(viewport.zoomed(3.0, 0.0, 0.0))
        for ((dx, dy) in listOf(9e5 to 9e5, -9e5 to 9e5, -9e5 to -9e5, 9e5 to -9e5)) {
            viewport.pan(dx, dy)
            val page = viewport.visiblePages().single()
            assertTrue(page.left <= 0 && page.right >= 1000 && page.top <= 0 && page.bottom >= 2000)
        }
        assertEquals(50.0, viewport.pan(50.0, 0.0), 0.0)
        assertEquals(PdfViewport.MAX_ZOOM, viewport.zoomed(100.0, 0.0, 0.0).zoom, 0.0)
        assertEquals(1.0, viewport.zoomed(0.1, 0.0, 0.0).zoom, 0.0)
        // The point under the fingers stays there
        val before = viewport.camera
        val after = viewport.zoomed(4.0, 500.0, 900.0)
        assertEquals((500 - before.x) / before.zoom, (500 - after.x) / after.zoom, 0.01)
    }

    @Test fun pagesTurnInReadingDirection() {
        val viewport = paged()
        viewport.turnBy(-300.0)
        assertEquals("There's nothing before the first page", 0.0, viewport.turn, 0.0)
        viewport.turnBy(300.0)
        assertEquals(1, viewport.neighbor(viewport.turn))
        val (current, next) = viewport.visiblePages()
        assertEquals(300.0, current.left, 0.0)
        assertEquals(300.0 - 1010, next.left, 0.0)
        viewport.finishTurn()
        assertEquals("Let go early", 0, viewport.page)
        viewport.turnBy(viewport.turnTo(1))
        viewport.finishTurn()
        assertEquals(1, viewport.page)
        assertEquals(0.0, viewport.turn, 0.0)

        val leftToRight = paged(rightToLeft = false)
        assertEquals(-1010.0, leftToRight.turnTo(1), 0.0)
        leftToRight.turnBy(-600.0)
        leftToRight.finishTurn()
        assertEquals(1, leftToRight.page)
    }

    @Test fun continuousPagesScrollAndZoomTogether() {
        val viewport = continuous()
        assertEquals(listOf(0, 1), viewport.visiblePages().map { it.index }.sorted())
        viewport.pan(0.0, -9e9)
        val last = viewport.visiblePages().first { it.index == 4 }
        assertEquals(2000.0, last.bottom, 0.01)
        assertEquals(4, viewport.page)
        viewport.goTo(2)
        assertEquals(250.0, viewport.visiblePages().first { it.index == 2 }.top, 0.01)
        viewport.moveTo(viewport.doubleTapTarget(500.0, 1000.0))
        assertEquals(2, viewport.page)
        val zoomed = viewport.visiblePages().first()
        assertEquals(2000.0, zoomed.width, 0.01)
        assertTrue(zoomed.left <= 0 && zoomed.right >= 1000)
    }

    @Test fun scrollingToTheEndReachesAShortLastPage() {
        val sizes = listOf(PdfPageSize(400f, 100f), PdfPageSize(400f, 600f), PdfPageSize(400f, 600f), PdfPageSize(400f, 100f))
        val viewport = PdfViewport(sizes, PdfPageMode.Continuous, true, gap = 10.0).apply { resize(1000, 2000) }
        assertEquals(0, viewport.page)
        viewport.pan(0.0, -10.0)
        assertEquals(1, viewport.page)
        viewport.pan(0.0, -9e9)
        assertEquals(3, viewport.page)
        viewport.pan(0.0, 9e9)
        assertEquals(0, viewport.page)
    }

    @Test fun rotatingKeepsThePlace() {
        val viewport = continuous(page = 3)
        viewport.pan(0.0, -100.0)
        fun fraction() = viewport.visiblePages().first { it.index == 3 }.let { (viewport.height / 2 - it.top) / it.height }
        val before = fraction()
        viewport.resize(2000, 1000)
        assertEquals(3, viewport.page)
        assertEquals(before, fraction(), 0.001)
        val paged = paged(page = 3)
        paged.moveTo(paged.zoomed(3.0, 0.0, 0.0))
        paged.resize(2000, 1000)
        assertEquals(3, paged.page)
        assertFalse(paged.isZoomed)
        assertEquals(1000.0, paged.visiblePages().single().height, 0.01)
    }

    @Test fun tilesCoverWhatIsVisibleAndNothingElse() {
        val page = PdfPlacedPage(0, -700.0, -300.0, 3000.0, 4500.0)
        val tiles = PdfTiles.visible(page, 1000, 2000)
        assertEquals(3 * 5, tiles.size)
        assertEquals(tiles.size, tiles.toSet().size)
        assertTrue(tiles.minOf { it.left } <= 700 && tiles.maxOf { it.left + it.width } >= 1700)
        assertTrue(tiles.minOf { it.top } <= 300 && tiles.maxOf { it.top + it.height } >= 2300)
        val edge = PdfTiles.visible(PdfPlacedPage(0, -2000.0, -2500.0, 3000.0, 4500.0), 1000, 2000)
        assertEquals(3000, edge.maxOf { it.left + it.width })
        assertEquals(4500, edge.maxOf { it.top + it.height })
        assertTrue(PdfTiles.visible(page.copy(left = 1200.0), 1000, 2000).isEmpty())
        // A very long page is held coarser instead of whole
        val long = PdfTiles.whole(0, 1000.0, 100_000.0, 4_000_000)
        assertTrue(long.width.toLong() * long.height <= 4_100_000)
        assertTrue(long.isWholePage)
    }

    @Test fun aCoverBoxIsMovedOntoThePage() {
        val page = PdfPlacedPage(0, 100.0, 200.0, 800.0, 1200.0)
        val inside = fitCoverBox(300f, 500f, 500f, 800f, page)
        assertEquals(0.25f, inside.left, 0.001f)
        assertEquals(0.5f, inside.bottom, 0.001f)
        val overlapping = fitCoverBox(0f, 100f, 200f, 400f, page)
        assertEquals(0f, overlapping.left, 0.001f)
        assertEquals(0f, overlapping.top, 0.001f)
        assertEquals(0.25f, overlapping.right, 0.001f)
        val large = fitCoverBox(-1000f, -1000f, 3000f, 5000f, page)
        assertEquals(1f, large.width, 0.001f)
        assertEquals(1f, large.height, 0.001f)
    }

    @Test fun theCoverBoxKeepsItsShapeOnScreen() {
        val box = PdfCoverBox.initial(1000f, 2000f)
        assertEquals(600f, box.width, 0.01f)
        val corner = box.moved(-9999f, 9999f)
        assertEquals(0f, corner.rect.left, 0.01f)
        assertEquals(2000f, corner.rect.bottom, 0.01f)
        for (handle in PdfCoverBox.Corner.entries) {
            val larger = box.resized(handle, handle.x * 9999f, handle.y * 9999f, 60f)
            assertTrue(larger.rect.left >= -0.01f && larger.rect.right <= 1000.01f && larger.rect.top >= -0.01f && larger.rect.bottom <= 2000.01f)
            assertEquals(box.width / box.height, larger.width / larger.height, 0.001f)
            assertEquals(60f, box.resized(handle, handle.x * -9999f, handle.y * -9999f, 60f).width, 0.01f)
        }
    }

    @Test fun theOutlineShowsWhereThePageIs() {
        val outline = listOf(
            PdfOutlineEntry("Cover", 0, 0), PdfOutlineEntry("Part", 0, null), PdfOutlineEntry("One", 1, 3), PdfOutlineEntry("Two", 1, 9),
        )
        assertEquals(0, currentOutlineEntry(outline, 2))
        assertEquals(2, currentOutlineEntry(outline, 8))
        assertEquals(3, currentOutlineEntry(outline, 20))
        assertNull(currentOutlineEntry(outline.drop(1), 1))
    }
}
