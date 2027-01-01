package it.rekeep.app.video

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mp4TracksTest {
    private fun bytes(write: DataOutputStream.() -> Unit) = ByteArrayOutputStream().also { DataOutputStream(it).write() }.toByteArray()

    private fun box(name: String, vararg content: ByteArray, long: Boolean = false): ByteArray {
        val inside = content.fold(ByteArray(0), ByteArray::plus)
        return bytes {
            writeInt(if (long) 1 else inside.size + 8)
            writeBytes(name)
            if (long) writeLong(inside.size + 16L)
            write(inside)
        }
    }

    private fun times(name: String, scale: Int, length: Long, wide: Boolean) = box(name, bytes {
        writeInt(if (wide) 1 shl 24 else 0)
        if (wide) { writeLong(0); writeLong(0) } else writeLong(0)
        writeInt(scale)
        if (wide) writeLong(length) else writeInt(length.toInt())
        write(ByteArray(80))
    })

    /** The movie counts thousandths, the track counts 12,800 in a second. */
    private fun track(kind: String, vararg edits: Pair<Long, Long>, wide: Boolean = false, length: Long = 64_000, samples: Long? = null): ByteArray {
        val list = box("elst", bytes {
            writeInt(if (wide) 1 shl 24 else 0)
            writeInt(edits.size)
            for ((long, from) in edits) {
                if (wide) { writeLong(long); writeLong(from) } else { writeInt(long.toInt()); writeInt(from.toInt()) }
                writeInt(1 shl 16)
            }
        })
        // The last one lasts longer than the others.
        val table = if (samples == null) ByteArray(0) else box("minf", box("vmhd", ByteArray(12)), box("stbl", box("stsd", ByteArray(8)), box("stts", bytes {
            for (number in listOf(0, 2, 9, 512, 1, samples.toInt() - 9 * 512)) writeInt(number)
        })))
        val media = box("mdia", times("mdhd", 12_800, length, wide), box("hdlr", ByteArray(8), kind.toByteArray(), ByteArray(13)), table)
        return if (edits.isEmpty()) box("trak", box("tkhd", ByteArray(84)), media)
        else box("trak", box("tkhd", ByteArray(84)), box("edts", list), media)
    }

    private fun movie(vararg tracks: ByteArray) = box("moov", times("mvhd", 1_000, 5_000, false), *tracks)

    private fun tracks(file: ByteArray, size: Long = file.size.toLong()) = mp4Tracks(size) { at, count ->
        if (at + count > file.size) null else file.copyOfRange(at.toInt(), at.toInt() + count)
    }

    private fun kinds(file: ByteArray) = tracks(file).map { it.kind }

    @Test
    fun findsTheTracksWhereverTheyAre() {
        val start = box("ftyp", ByteArray(12))
        assertEquals(listOf("vide", "soun"), kinds(start + movie(track("vide"), track("soun")) + box("mdat", ByteArray(50))))
        // After the images, as cameras write it, also in a file of more than 4 GB.
        assertEquals(listOf("soun", "vide"), kinds(start + box("mdat", ByteArray(50), long = true) + movie(track("soun"), track("vide"))))
    }

    @Test
    fun doesNotInventTracks() {
        assertEquals(listOf("vide", "tmcd"), kinds(movie(track("vide"), track("tmcd"))))
        // Only words among the images.
        assertEquals(listOf("vide"), kinds(movie(track("vide")) + box("mdat", track("soun"))))
        assertEquals(emptyList<String>(), kinds(ByteArray(0)))
        assertEquals(emptyList<String>(), kinds("RIFF, or any other file without boxes".toByteArray()))
    }

    @Test
    fun tellsWhatIsHiddenInTheMiddleOrAtTheEnd() {
        for (wide in listOf(false, true)) {
            fun video(vararg edits: Pair<Long, Long>, length: Long = 64_000) =
                tracks(movie(track("vide", *edits, wide = wide, length = length))).single()
            // Whole, in every way to say it: 5 seconds.
            for (whole in listOf(
                video(), video(5_000L to 0L), video(0L to 0L), video(4_920L to 1_024L), video(5_000L to 0L, 0L to 0L),
                // The beginning is looked for among the images. Without a known length nothing can be said.
                video(4_000L to 12_800L), video(3_000L to 0L, length = if (wide) -1 else 0xffff_ffffL), video(3_000L to 0L, length = 0),
            )) assertFalse(whole.hidesMiddleOrEnd)
            assertEquals(5_000L, video().lengthMs)
            assertTrue(video(1_000L to 0L, 2_000L to 38_400L).hidesMiddleOrEnd)
            assertTrue(video(4_000L to 0L).hidesMiddleOrEnd)
            assertTrue(video(2_000L to 12_800L).hidesMiddleOrEnd)
            val late = video(1_500L to -1L, 5_000L to 0L)
            assertEquals(1_500L to false, late.waitMs to late.hidesMiddleOrEnd)
        }
    }

    /** Android since version 11 counts the wait in the length of the track, and ffmpeg does not. */
    @Test
    fun aWaitIsNotAHiddenEnd() {
        fun video(told: Long, samples: Long, shownMs: Long) =
            tracks(movie(track("vide", 1_500L to -1L, shownMs to 0L, length = told, samples = samples))).single()
        for (told in listOf(64_000L, 64_000L + 19_200)) {
            assertFalse(video(told, 64_000, 5_000).hidesMiddleOrEnd)
            assertEquals(5_000L to 1_500L, video(told, 64_000, 5_000).run { lengthMs to waitMs })
            assertTrue(video(told, 64_000, 4_000).hidesMiddleOrEnd)
        }
    }

    @Test
    fun aDamagedFileEndsTheSearch() {
        val whole = movie(track("vide", 1_000L to 0L, 2_000L to 38_400L, samples = 64_000), track("soun", 5_000L to 1_024L, wide = true))
        for (end in whole.indices) tracks(whole.copyOf(end), whole.size.toLong())
        for (at in whole.indices) for (value in listOf(0, 1, 0x7f, 0xff)) tracks(whole.copyOf().also { it[at] = value.toByte() })
        // Very many boxes.
        var reads = 0
        assertTrue(mp4Tracks(Long.MAX_VALUE) { _, _ -> reads++; byteArrayOf(0, 0, 0, 8, 102, 114, 101, 101) }.isEmpty())
        assertEquals(10_000, reads)
    }
}
