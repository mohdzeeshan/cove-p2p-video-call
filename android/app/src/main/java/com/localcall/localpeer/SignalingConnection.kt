package com.localcall.localpeer

import android.util.Log
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal enum class DisconnectReason(val wire: String) {
  LOCAL("local"),
  REMOTE("remote"),
  TIMEOUT("timeout"),
  ERROR("error"),
}

internal enum class PeerRole {
  HOST,
  CLIENT,
}

/**
 * One open peer socket: a reader thread, a writer thread and the line protocol on top. (Named
 * SignalingConnection so it never collides with org.webrtc.PeerConnection.)
 *
 * Event contract, which the call controller depends on. Every event carries this connection's
 * [id], so the controller can drop events of a connection it already gave up on. Every event is
 * emitted while holding [lock],
 * which the transport shares between all its connections:
 * - `connected` is emitted exactly once, from [start], before the reader thread exists, so no
 *   message of this connection can overtake it.
 * - `disconnected` flips [state] to CLOSED under the lock the reader delivers messages under, so
 *   every message read before the close is emitted first and none after it. It fires at most once,
 *   and only if `connected` did, so a stale connection's late thread failures are no-ops.
 * - Before emitting `disconnected`, [onClosed] frees the transport's peer slot: whoever reacts to
 *   the event can connect again at once. A successor's `connected` still cannot overtake it,
 *   because the successor needs the same lock to emit.
 *
 * Writes: everything (JS lines and the "#" heartbeat) goes through [outbox] and is written by the
 * single writer thread, so lines never interleave and the caller never blocks on a slow socket.
 * A send's callback fires only after the bytes were written and flushed.
 */
internal class SignalingConnection(
  private val socket: Socket,
  val role: PeerRole,
  private val config: SignalingTransport.Config,
  private val listener: SignalingTransport.Listener,
  private val timer: ScheduledExecutorService,
  private val describeError: (Throwable) -> String,
  /** The transport's event lock. Lock order: this lock, then the transport's state lock. */
  private val lock: Any,
  /** Frees the transport's peer slot; called once, under [lock]. */
  private val onClosed: (SignalingConnection) -> Unit,
) {
  private enum class State {
    NEW,
    OPEN,
    CLOSED,
  }

  private sealed interface Outgoing {
    class Line(val bytes: ByteArray, val done: (Boolean) -> Unit) : Outgoing

    /** Ends the writer. Graceful: flush what is queued ahead of it, then half-close. */
    class Finish(val graceful: Boolean) : Outgoing
  }

  val remoteAddress: InetAddress? = socket.inetAddress
  val id: Int = NEXT_ID.incrementAndGet()
  // Written only under [lock]; volatile so the writer can skip heartbeats without taking it.
  @Volatile private var state = State.NEW
  private val outbox = LinkedBlockingQueue<Outgoing>()
  private val readerExited = CountDownLatch(1)

  /** Emits `connected` and starts the I/O threads. False if the connection was closed first. */
  fun start(): Boolean {
    synchronized(lock) {
      if (state != State.NEW) return false
      state = State.OPEN
      listener.onConnected(id, remoteAddress?.hostAddress.orEmpty())
    }
    startDaemonThread("Cove-writer-$id", ::writerLoop)
    startDaemonThread("Cove-reader-$id", ::readerLoop)
    return true
  }

  /** Queues one framed line. [done] gets true once it is flushed, false if it never will be. */
  fun send(bytes: ByteArray, done: (Boolean) -> Unit) {
    // Checked under the lock close() takes, so nothing is queued after the writer's final drain.
    val queued =
      synchronized(lock) {
        if (state == State.OPEN) outbox.add(Outgoing.Line(bytes, done)) else false
      }
    if (!queued) done(false)
  }

  /** Idempotent. Safe from any thread, including this connection's own reader and writer. */
  fun close(reason: DisconnectReason, message: String) {
    val wasOpen: Boolean
    synchronized(lock) {
      if (state == State.CLOSED) return
      wasOpen = state == State.OPEN
      state = State.CLOSED
      onClosed(this)
      if (wasOpen) listener.onDisconnected(id, reason, message)
    }
    if (wasOpen && reason == DisconnectReason.LOCAL) {
      // The controller calls disconnect() right after sending "leave": let the writer flush every line
      // already accepted, then half-close so the peer reads them followed by a clean EOF. The
      // timer bounds this if the peer stopped reading and a write is stuck.
      outbox.add(Outgoing.Finish(graceful = true))
      scheduleForcedClose()
    } else {
      closeQuietly(socket)
      outbox.add(Outgoing.Finish(graceful = false))
    }
  }

  private fun readerLoop() {
    try {
      val reader = LineReader(socket.getInputStream(), config.maxLineBytes)
      while (true) {
        val line = reader.readLine() ?: break
        if (line.isEmpty() || line == HEARTBEAT) continue
        synchronized(lock) { if (state == State.OPEN) listener.onMessage(id, line) }
      }
      close(DisconnectReason.REMOTE, "Peer closed the connection")
    } catch (e: SocketTimeoutException) {
      close(DisconnectReason.TIMEOUT, "No data from the peer for ${config.peerTimeoutMs} ms")
    } catch (e: IOException) {
      // Also the normal exit after a local close (the socket was closed under us): close() is
      // then a no-op.
      close(DisconnectReason.ERROR, describeError(e))
    } catch (e: RuntimeException) {
      Log.e(TAG, "Reader $id failed", e)
      close(DisconnectReason.ERROR, describeError(e))
    } finally {
      readerExited.countDown()
    }
  }

  private fun writerLoop() {
    var current: Outgoing.Line? = null
    try {
      val out = socket.getOutputStream()
      var nextHeartbeatAt = monotonicMillis() + config.heartbeatIntervalMs
      while (true) {
        val now = monotonicMillis()
        if (now >= nextHeartbeatAt) {
          if (state == State.OPEN) write(out, HEARTBEAT_LINE)
          nextHeartbeatAt = now + config.heartbeatIntervalMs
        }
        when (val item = outbox.poll(nextHeartbeatAt - monotonicMillis(), TimeUnit.MILLISECONDS)) {
          null -> Unit
          is Outgoing.Line -> {
            current = item
            write(out, item.bytes)
            current = null
            item.done(true)
          }
          is Outgoing.Finish -> {
            if (item.graceful) finishGracefully()
            return
          }
        }
      }
    } catch (e: IOException) {
      current?.done(false)
      // The peer may have sent "bye" and closed; a write then fails with EPIPE/reset while that
      // line still sits unread in our receive buffer. Give the reader a moment to deliver it (and
      // to report the close itself) before tearing the socket down.
      awaitReader(WRITE_FAILURE_READER_GRACE_MS)
      close(DisconnectReason.ERROR, describeError(e))
    } catch (e: InterruptedException) {
      current?.done(false)
      close(DisconnectReason.ERROR, "Signaling writer interrupted")
    } catch (e: RuntimeException) {
      current?.done(false)
      Log.e(TAG, "Writer $id failed", e)
      close(DisconnectReason.ERROR, describeError(e))
    } finally {
      // Every exit path above has made the state CLOSED, so send() can no longer add to outbox.
      // close() leaves the socket open when it was already CLOSED (a failure during the graceful
      // flush), hence the explicit close here.
      closeQuietly(socket)
      drainOutbox()
    }
  }

  @Throws(IOException::class)
  private fun write(out: OutputStream, bytes: ByteArray) {
    out.write(bytes)
    out.flush()
  }

  private fun finishGracefully() {
    try {
      socket.shutdownOutput()
      // Wait for the peer's FIN (the reader exits on EOF). Closing with unread input would send
      // RST instead of FIN, which the peer may surface as an error rather than a clean close.
      awaitReader(config.closeGraceMs)
    } catch (_: IOException) {
    } finally {
      closeQuietly(socket)
    }
  }

  private fun awaitReader(timeoutMs: Long) {
    try {
      readerExited.await(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
    }
  }

  private fun scheduleForcedClose() {
    try {
      timer.schedule(
        { closeQuietly(socket) },
        config.closeGraceMs + FORCED_CLOSE_SLACK_MS,
        TimeUnit.MILLISECONDS,
      )
    } catch (_: RejectedExecutionException) {
      closeQuietly(socket)
    }
  }

  private fun drainOutbox() {
    while (true) {
      val item = outbox.poll() ?: return
      if (item is Outgoing.Line) item.done(false)
    }
  }

  companion object {
    const val HEARTBEAT = "#"
    private val HEARTBEAT_LINE = "#\n".toByteArray(Charsets.UTF_8)
    private const val FORCED_CLOSE_SLACK_MS = 500L
    private const val WRITE_FAILURE_READER_GRACE_MS = 500L
    private val NEXT_ID = AtomicInteger()
  }
}
