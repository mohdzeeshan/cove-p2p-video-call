package com.localcall.localpeer

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LineReaderTest {
  /** Delivers at most one byte per read(), like a very fragmented TCP stream. */
  private class TrickleStream(bytes: ByteArray) : InputStream() {
    private val inner = ByteArrayInputStream(bytes)

    override fun read(): Int = inner.read()

    override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, minOf(len, 1))
  }

  @Test
  fun splitsLinesStripsCarriageReturnAndDropsPartialTail() {
    val reader = LineReader(ByteArrayInputStream("a\r\nb\n\n#\nunterminated".toByteArray()), 1024)
    assertEquals("a", reader.readLine())
    assertEquals("b", reader.readLine())
    assertEquals("", reader.readLine())
    assertEquals("#", reader.readLine())
    assertNull(reader.readLine())
  }

  @Test
  fun decodesMultiByteCharactersSplitAcrossReads() {
    val text = "héllo 👋 日本"
    val reader = LineReader(TrickleStream("$text\nnext\n".toByteArray(Charsets.UTF_8)), 1024, bufferSize = 3)
    assertEquals(text, reader.readLine())
    assertEquals("next", reader.readLine())
    assertNull(reader.readLine())
  }

  @Test
  fun acceptsLineAtTheLimit() {
    val reader = LineReader(ByteArrayInputStream("1234\n".toByteArray()), 4)
    assertEquals("1234", reader.readLine())
  }

  @Test(expected = LineTooLongException::class)
  fun rejectsLineOverTheLimit() {
    LineReader(ByteArrayInputStream("12345\n".toByteArray()), 4).readLine()
  }

  @Test
  fun truncatesUtf8OnCodePointBoundaries() {
    assertEquals("ab", truncateUtf8("abc", 2))
    assertEquals("", truncateUtf8("é", 1))
    assertEquals("a👋", truncateUtf8("a👋b", 5))
    assertEquals("Pixel 7", truncateUtf8("Pixel 7", 63))
  }
}
