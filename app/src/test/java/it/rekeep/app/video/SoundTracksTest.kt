package it.rekeep.app.video

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundTracksTest {
    private fun box(name: String, vararg content: ByteArray, long: Boolean = false): ByteArray {
        val inside = content.fold(ByteArray(0), ByteArray::plus)
        val out = ByteArrayOutputStream()
        DataOutputStream(out).run {
            writeInt(if (long) 1 else inside.size + 8)
            writeBytes(name)
            if (long) writeLong(inside.size + 16L)
            write(inside)
        }
        return out.toByteArray()
    }

    private fun track(kind: String) =
        box("trak", box("tkhd", ByteArray(84)), box("mdia", box("mdhd", ByteArray(24)), box("hdlr", ByteArray(8), kind.toByteArray(), ByteArray(13))))

    private fun says(file: ByteArray, size: Long = file.size.toLong()) = declaresSound(size) { at, count ->
        if (at + count > file.size) null else file.copyOfRange(at.toInt(), at.toInt() + count)
    }

    @Test
    fun findsTheSoundWhereverItIs() {
        val start = box("ftyp", ByteArray(12))
        assertTrue(says(start + box("moov", box("mvhd", ByteArray(100)), track("vide"), track("soun"))))
        assertTrue(says(start + box("moov", track("soun"), track("vide")) + box("mdat", ByteArray(50))))
        // After the images, as cameras write it, also in a file of more than 4 GB.
        assertTrue(says(start + box("mdat", ByteArray(50), long = true) + box("moov", track("vide"), track("soun"))))
    }

    @Test
    fun doesNotInventOne() {
        assertFalse(says(box("ftyp", ByteArray(12)) + box("moov", track("vide"), track("tmcd"))))
        // Only a word among the images.
        assertFalse(says(box("moov", track("vide")) + box("mdat", track("soun"))))
        assertFalse(says(ByteArray(0)))
        assertFalse(says("RIFF, or any other file without boxes".toByteArray()))
    }

    @Test
    fun aDamagedFileEndsTheSearch() {
        val whole = box("moov", track("vide"), track("soun"))
        for (end in 0 until whole.size) says(whole.copyOf(end), whole.size.toLong())
        for (at in whole.indices) for (value in listOf(0, 1, 0x7f, 0xff)) says(whole.copyOf().also { it[at] = value.toByte() })
        // Very many boxes.
        var reads = 0
        assertFalse(declaresSound(Long.MAX_VALUE) { _, _ -> reads++; byteArrayOf(0, 0, 0, 8, 102, 114, 101, 101) })
        assertEquals(10_000, reads)
    }
}
