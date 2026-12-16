package com.localcall.localpeer

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

internal const val TAG = "CoveCall"

internal fun closeQuietly(closeable: Closeable?) {
  if (closeable == null) return
  try {
    closeable.close()
  } catch (_: IOException) {
  } catch (_: RuntimeException) {
  }
}

/** Daemon threads with recognisable names, so a stuck thread is easy to attribute in a dump. */
internal fun namedThreadFactory(prefix: String): ThreadFactory {
  val counter = AtomicInteger()
  return ThreadFactory { runnable ->
    Thread(runnable, "$prefix-${counter.incrementAndGet()}").apply { isDaemon = true }
  }
}

internal fun startDaemonThread(name: String, body: () -> Unit): Thread =
  Thread(body, name).apply {
    isDaemon = true
    start()
  }

internal fun monotonicMillis(): Long = System.nanoTime() / 1_000_000

/**
 * Truncates [value] to at most [maxBytes] of UTF-8 without splitting a code point. DNS-SD instance
 * names are a single DNS label, limited to 63 bytes.
 */
internal fun truncateUtf8(value: String, maxBytes: Int): String {
  val out = StringBuilder()
  var bytes = 0
  var index = 0
  while (index < value.length) {
    val codePoint = value.codePointAt(index)
    val size =
      when {
        codePoint < 0x80 -> 1
        codePoint < 0x800 -> 2
        codePoint < 0x10000 -> 3
        else -> 4
      }
    if (bytes + size > maxBytes) break
    out.appendCodePoint(codePoint)
    bytes += size
    index += Character.charCount(codePoint)
  }
  return out.toString()
}
