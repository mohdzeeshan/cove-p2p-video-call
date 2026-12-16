package com.localcall.localpeer

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

internal class LineTooLongException(limit: Int) :
  IOException("Peer sent a line longer than $limit bytes")

/**
 * Splits a byte stream into "\n"-terminated lines.
 *
 * Works on bytes and decodes each complete line as UTF-8, so a multi-byte character split across
 * two TCP reads is never mangled. A trailing "\r" is dropped. Lines are capped at [maxLineBytes] so
 * a misbehaving peer cannot make us buffer without bound. Not thread-safe: one reader thread owns
 * it.
 */
internal class LineReader(
  private val input: InputStream,
  private val maxLineBytes: Int,
  bufferSize: Int = 8 * 1024,
) {
  private val buffer = ByteArray(bufferSize)
  private var position = 0
  private var limit = 0
  private val pending = ByteArrayOutputStream()

  /**
   * Returns the next line without its terminator, or null at end of stream. A partial line before
   * end of stream is discarded: it is not a complete message.
   */
  @Throws(IOException::class)
  fun readLine(): String? {
    while (true) {
      for (i in position until limit) {
        if (buffer[i] == LF) {
          append(position, i - position)
          position = i + 1
          return takeLine()
        }
      }
      append(position, limit - position)
      position = 0
      limit = 0
      val read = input.read(buffer)
      if (read < 0) return null
      limit = read
    }
  }

  private fun append(offset: Int, length: Int) {
    if (length == 0) return
    if (pending.size() + length > maxLineBytes) throw LineTooLongException(maxLineBytes)
    pending.write(buffer, offset, length)
  }

  private fun takeLine(): String {
    val bytes = pending.toByteArray()
    pending.reset()
    val end = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == CR) bytes.size - 1 else bytes.size
    return String(bytes, 0, end, Charsets.UTF_8)
  }

  private companion object {
    const val LF = '\n'.code.toByte()
    const val CR = '\r'.code.toByte()
  }
}
