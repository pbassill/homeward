package io.github.pbassill.homeward.core.encoding

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EncodingTest {
    @Test
    fun `round trips every length`() {
        for (size in 0..70) {
            val bytes = ByteArray(size) { (it * 37 + size).toByte() }
            val text = B64u.encode(bytes)
            assertTrue('=' !in text)
            assertArrayEquals(bytes, B64u.decode(text))
        }
    }

    @Test
    fun `accepts only the canonical spelling`() {
        assertArrayEquals(byteArrayOf(-1), B64u.decode("_w"))
        for (bad in listOf("_w==", "_x", "/w", "_w\n", " _w", "_", "é")) assertNull(bad, B64u.decode(bad))
        assertNull(B64u.decode("_w", size = 2))
    }

    @Test
    fun `ids are valid and do not repeat`() {
        val ids = List(100) { Ids.random() }
        assertTrue(ids.all(Ids::isValid))
        assertEquals(100, ids.toSet().size)
        assertNotEquals(ids[0], ids[1])
    }
}
