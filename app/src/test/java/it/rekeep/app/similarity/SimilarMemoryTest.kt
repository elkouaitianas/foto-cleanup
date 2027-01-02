package it.rekeep.app.similarity

import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Test

class SimilarMemoryTest {
    private val photos = (1L..3L).map { IndexedMedia("phone", it, MediaKind.IMAGE, 10, 5, 1, "scan") }
    private val memory = SimilarMemory()
    private var searches = 0

    @Test
    fun onlyTheSamePhotosAreNotComparedAgain() {
        search(photos)
        // Another scan that changed nothing.
        search(photos.map { it.copy(reconciliationToken = "later") })
        assertEquals(1, searches)
        search(photos.take(2))
        search(photos)
        search(photos.take(2) + photos[2].copy(generation = 2))
        search(photos.reversed())
        assertEquals(5, searches)
    }

    /** A cancelled search leaves nothing behind. */
    @Test
    fun whatFailsIsNotRemembered() {
        runCatching { memory.groups(photos) { error("Cancelled") } }
        search(photos)
        assertEquals(1, searches)
    }

    private fun search(photos: List<IndexedMedia>) {
        val groups = memory.groups(photos) {
            searches++
            listOf(photos)
        }
        assertEquals(photos.map { it.id }, groups.single().map { it.id })
    }
}
