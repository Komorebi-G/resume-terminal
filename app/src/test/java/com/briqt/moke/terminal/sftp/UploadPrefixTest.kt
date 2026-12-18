package com.briqt.moke.terminal.sftp

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class UploadPrefixTest {
    private fun matches(local: ByteArray, remote: ByteArray, bytes: Long, cancelled: () -> Boolean = { false }): Boolean =
        uploadPrefixMatches(ByteArrayInputStream(local), bytes, cancelled) { position, buffer, offset, count ->
            if (position >= remote.size) -1 else {
                val length = minOf(count, 7, remote.size - position.toInt())
                remote.copyInto(buffer, offset, position.toInt(), position.toInt() + length)
                length
            }
        }

    @Test fun `short SFTP reads compare the complete prefix and leave local source at its boundary`() {
        val original = ByteArray(70_000) { (it % 251).toByte() }
        assertTrue(matches(original, original, 65_000))
        val stream = ByteArrayInputStream(original)
        assertTrue(uploadPrefixMatches(stream, 100, { false }) { position, buffer, offset, count ->
            original.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
            count
        })
        assertEquals(original[100].toInt() and 255, stream.read())
    }

    @Test fun `same length edits and replaced partial remote files cannot resume`() {
        val original = ByteArray(1000) { (it % 251).toByte() }
        val changed = original.copyOf().also { it[400] = 99 }
        assertFalse(matches(changed, original, 500))
        assertFalse(matches(original, changed, 500))
        assertFalse(matches(original.copyOf(400), original, 500))
        assertFalse(matches(original, original.copyOf(400), 500))
        assertFalse(matches(original, original, 500) { true })
    }
}
