package com.milan.music.data.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryCacheCodecTest {

    @Test
    fun `round trips an empty snapshot and its revision`() {
        val decoded = LibraryCacheCodec.decode(LibraryCacheCodec.encode(42L, emptyList()))
        assertEquals(42L, decoded?.revision)
        assertEquals(emptyList<CacheRow>(), decoded?.rows)
    }

    @Test
    fun `round trips unicode, blanks and all columns`() {
        val rows = listOf(
            CacheRow(
                id = 7L,
                uri = "content://media/external/audio/media/7",
                title = "晴天 🎵",
                artist = "周杰伦",
                album = "叶惠美",
                albumId = 99L,
                duration = 269_000L,
                sizeBytes = 5_000_000L,
                year = 2003,
                trackNumber = 3,
                dateAdded = 1_700_000_000L,
                dateModified = 1_700_000_001L,
                albumArtist = "周杰伦",
            ),
            CacheRow(id = 8L, uri = "", title = "", artist = "", album = ""),
        )
        val bytes = LibraryCacheCodec.encode(1L, rows)

        assertEquals(rows, LibraryCacheCodec.decode(bytes)?.rows)
    }

    @Test
    fun `rejects a corrupted payload`() {
        val bytes = LibraryCacheCodec.encode(1L, listOf(CacheRow(id = 1L, uri = "u")))
        bytes[bytes.lastIndex] = (bytes.last() + 1).toByte()

        assertNull(LibraryCacheCodec.decode(bytes))
    }

    @Test
    fun `rejects a truncated file`() {
        val bytes = LibraryCacheCodec.encode(1L, listOf(CacheRow(id = 1L, uri = "u")))

        assertNull(LibraryCacheCodec.decode(bytes.copyOf(bytes.size - 3)))
        assertNull(LibraryCacheCodec.decode(bytes.copyOf(10)))
    }

    @Test
    fun `rejects an unknown version`() {
        val bytes = LibraryCacheCodec.encode(1L, emptyList())
        bytes[7] = 2

        assertNull(LibraryCacheCodec.decode(bytes))
    }

    @Test
    fun `round trips five thousand rows`() {
        val rows = List(5_000) { index ->
            CacheRow(
                id = index.toLong(),
                uri = "content://media/external/audio/media/$index",
                title = "Track $index",
                artist = "Artist ${index % 200}",
                album = "Album ${index % 400}",
                albumId = (index % 400).toLong(),
                duration = 180_000L + index,
                sizeBytes = 4_000_000L + index,
                year = 1990 + index % 30,
                trackNumber = index % 20,
                dateAdded = 1_600_000_000L + index,
                dateModified = 1_600_000_001L + index,
                albumArtist = "Artist ${index % 200}",
            )
        }

        val decoded = LibraryCacheCodec.decode(LibraryCacheCodec.encode(123L, rows))

        assertEquals(123L, decoded?.revision)
        assertEquals(rows, decoded?.rows)
    }
}
