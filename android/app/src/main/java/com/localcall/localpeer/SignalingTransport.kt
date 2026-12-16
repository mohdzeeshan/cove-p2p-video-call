package com.localcall.localpeer

import android.util.Log
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal sealed interface ConnectResult {
  data object Connected : ConnectResult

  data object AlreadyConnected : ConnectResult

  data class Failed(val message: String) : ConnectResult
}

/**
 * Signaling transport: an optional listening socket (host role) and at most ONE peer connection
 * (either accepted by that server or opened by [connect]).
 *
 * Plain java.net and no Android APIs, so it runs in JVM unit tests. All public methods are
 * thread-safe and never block on the network: accept, connect and busy replies run on their own
 * threads, socket I/O on each [SignalingConnection]'s reader and writer.
 *
 * Locking: [lock] guards the fields below and is never held while calling into a connection.
 * [eventLock] is shared by all connections and serialises their events; a closing connection
 * clears [current] (taking [lock]) and emits `disconnected` under it, so the next peer's
 * `connected` always follows the previous peer's `disconnected`. Order: [eventLock], then [lock].
 */
internal class SignalingTransport(
  private val listener: Listener,
  private val config: Config = Config(),
  /** Called on an I/O thread before a client socket connects (e.g. to bind it to Wi-Fi). */
  private val prepareClientSocket: (Socket, InetAddress) -> Unit = { _, _ -> },
  private val describeError: (Throwable) -> String = { it.message ?: it.javaClass.simpleName },
) {
  /**
   * Events of every connection, in order (see [SignalingConnection]). `connectionId` identifies
   * the connection; `remoteAddress` is the peer's IP address.
   */
  interface Listener {
    fun onConnected(connectionId: Int, remoteAddress: String)

    fun onMessage(connectionId: Int, data: String)

    fun onDisconnected(connectionId: Int, reason: DisconnectReason, message: String)
  }

  data class Config(
    /** Port the server tries first; 0 = any free port. Taken ports fall back to a free one. */
    val preferredPort: Int = 0,
    val heartbeatIntervalMs: Long = 2_000,
    /** No bytes at all for this long means the peer is dead. */
    val peerTimeoutMs: Int = 6_000,
    val connectTimeoutMs: Int = 5_000,
    val maxLineBytes: Int = 1 shl 20,
    /** How long a local close waits to flush queued lines and receive the peer's FIN. */
    val closeGraceMs: Long = 2_000,
    /** How long a rejected ("busy") socket is kept to deliver the line and a clean FIN. */
    val busyLingerMs: Long = 2_000,
    /**
     * A new connection from the address of the current host-side peer replaces that peer instead
     * of being answered "busy". After a Wi-Fi blip the client reconnects before our 6 s timeout
     * has noticed that its old socket is dead.
     */
    val replaceSameAddressPeer: Boolean = true,
  )

  private class PendingConnect(val socket: Socket) {
    var cancelled = false // guarded by lock
  }

  private val lock = Any()
  private val eventLock = Any()
  private var server: ServerSocket? = null
  private var current: SignalingConnection? = null
  private var pendingConnect: PendingConnect? = null
  private val rejecting = HashSet<Socket>()
  private var released = false

  // Short-lived work: client connects (bounded by connectTimeoutMs) and busy replies (bounded by
  // busyLingerMs). Threads die after 30 s idle.
  private val io: ExecutorService =
    ThreadPoolExecutor(
      0,
      Int.MAX_VALUE,
      30,
      TimeUnit.SECONDS,
      SynchronousQueue(),
      namedThreadFactory("Cove-io"),
    )

  // Forced closes after a graceful local close. Delayed tasks still run after shutdown() (the
  // default policy), so release() cannot strand a socket.
  private val timer =
    ScheduledThreadPoolExecutor(1, namedThreadFactory("Cove-timer")).apply {
      removeOnCancelPolicy = true
    }

  // ---- Host ------------------------------------------------------------------------------------

  /**
   * Opens a listening socket on the wildcard address (it survives Wi-Fi changes and serves every
   * interface, including a hotspot) and starts accepting. Tries [Config.preferredPort] first and
   * falls back to an ephemeral port when that one is taken.
   *
   * @return the port.
   */
  @Throws(IOException::class)
  fun startServer(preferredPort: Int = config.preferredPort): Int {
    synchronized(lock) {
      check(!released) { "Signaling transport has been released" }
      check(server == null) { "Signaling server is already running" }
    }
    val serverSocket =
      if (preferredPort == 0) {
        bindServer(0)
      } else {
        try {
          bindServer(preferredPort)
        } catch (e: BindException) {
          Log.i(TAG, "Port $preferredPort is taken (${describeError(e)}); using a free port")
          bindServer(0)
        }
      }
    synchronized(lock) {
      if (released || server != null) {
        closeQuietly(serverSocket)
        throw IOException("Signaling transport is shutting down")
      }
      server = serverSocket
    }
    startDaemonThread("Cove-accept") { acceptLoop(serverSocket) }
    return serverSocket.localPort
  }

  @Throws(IOException::class)
  private fun bindServer(port: Int): ServerSocket {
    // A ServerSocket whose bind failed cannot be bound again, so each attempt gets a new one.
    val serverSocket = ServerSocket()
    try {
      // Restarting the host right after a stop must not fail on connections still in TIME_WAIT.
      serverSocket.reuseAddress = true
      serverSocket.bind(InetSocketAddress(port), ACCEPT_BACKLOG)
      return serverSocket
    } catch (e: IOException) {
      closeQuietly(serverSocket)
      throw e
    } catch (e: RuntimeException) {
      closeQuietly(serverSocket)
      throw e
    }
  }

  /** Stops listening. Does not touch the current peer; see [disconnect]. Idempotent. */
  fun stopServer() {
    val serverSocket: ServerSocket?
    val busy: List<Socket>
    synchronized(lock) {
      serverSocket = server
      server = null
      busy = rejecting.toList()
      rejecting.clear()
    }
    closeQuietly(serverSocket) // the accept thread sees isClosed and exits
    busy.forEach { closeQuietly(it) }
  }

  private fun acceptLoop(serverSocket: ServerSocket) {
    var backoffMs = MIN_ACCEPT_BACKOFF_MS
    while (true) {
      val socket =
        try {
          serverSocket.accept()
        } catch (e: IOException) {
          if (serverSocket.isClosed) return
          Log.w(TAG, "accept() failed: ${describeError(e)}")
          null
        } catch (e: RuntimeException) { // e.g. SecurityException under local-network restrictions
          if (serverSocket.isClosed) return
          Log.w(TAG, "accept() failed: ${describeError(e)}")
          null
        }
      if (socket == null) {
        // Transient failure (e.g. EMFILE): back off instead of spinning, keep the server alive.
        try {
          Thread.sleep(backoffMs)
        } catch (_: InterruptedException) {
          return
        }
        backoffMs = (backoffMs * 2).coerceAtMost(MAX_ACCEPT_BACKOFF_MS)
        continue
      }
      backoffMs = MIN_ACCEPT_BACKOFF_MS
      try {
        handleIncoming(serverSocket, socket)
      } catch (e: RuntimeException) {
        // One bad socket must not end the accept loop: the host keeps listening.
        Log.e(TAG, "Handling an incoming connection failed", e)
        closeQuietly(socket)
      }
    }
  }

  private fun handleIncoming(serverSocket: ServerSocket, socket: Socket) {
    // At most two passes: the second runs only after replacing a stale peer from the same address.
    for (pass in 0..1) {
      var accepted: SignalingConnection? = null
      var replaced: SignalingConnection? = null
      synchronized(lock) {
        if (released || server !== serverSocket) {
          closeQuietly(socket)
          return
        }
        val existing = current
        if (existing == null && pendingConnect == null) {
          accepted = createConnection(socket, PeerRole.HOST) ?: return
          current = accepted
        } else if (pass == 0 && existing != null && isSamePeerReconnecting(existing, socket)) {
          replaced = existing
        }
      }
      accepted?.let {
        it.start()
        return
      }
      val stale = replaced ?: break
      Log.i(TAG, "Peer ${socket.inetAddress} reconnected; replacing its previous connection")
      // Emits `disconnected` for the old connection and clears `current` before we retry.
      stale.close(DisconnectReason.REMOTE, "Peer reconnected; previous connection replaced")
    }
    rejectBusy(socket)
  }

  private fun isSamePeerReconnecting(existing: SignalingConnection, socket: Socket): Boolean =
    config.replaceSameAddressPeer &&
      existing.role == PeerRole.HOST &&
      existing.remoteAddress != null &&
      existing.remoteAddress == socket.inetAddress

  /** Sends {"t":"busy"}, half-closes, and lingers briefly so the client reads it before EOF. */
  private fun rejectBusy(socket: Socket) {
    synchronized(lock) {
      if (released) {
        closeQuietly(socket)
        return
      }
      rejecting += socket
    }
    val task = Runnable {
      try {
        socket.soTimeout = config.busyLingerMs.toInt()
        socket.getOutputStream().apply {
          write(BUSY_LINE)
          flush()
        }
        socket.shutdownOutput()
        // Drain until the client closes, or the linger expires. Closing with unread input (the
        // client's "hello") would send RST, which can race the busy line on the client side.
        val deadline = monotonicMillis() + config.busyLingerMs
        val input = socket.getInputStream()
        val sink = ByteArray(1024)
        while (monotonicMillis() < deadline && input.read(sink) >= 0) {
          // discard
        }
      } catch (_: IOException) {
        // timeout or reset: nothing more to do for a rejected client
      } catch (e: RuntimeException) {
        Log.w(TAG, "Busy reply failed: ${describeError(e)}")
      } finally {
        closeQuietly(socket)
        synchronized(lock) { rejecting -= socket }
      }
    }
    try {
      io.execute(task)
    } catch (_: RejectedExecutionException) {
      closeQuietly(socket)
      synchronized(lock) { rejecting -= socket }
    }
  }

  // ---- Client ----------------------------------------------------------------------------------

  /** Opens a client connection. [onResult] runs exactly once, on an unspecified thread. */
  fun connect(host: String, port: Int, onResult: (ConnectResult) -> Unit) {
    val attempt = PendingConnect(Socket())
    val refusal: ConnectResult? =
      synchronized(lock) {
        when {
          released -> ConnectResult.Failed("Signaling transport has been released")
          current != null || pendingConnect != null -> ConnectResult.AlreadyConnected
          else -> {
            pendingConnect = attempt
            null
          }
        }
      }
    if (refusal != null) {
      closeQuietly(attempt.socket)
      onResult(refusal)
      return
    }
    try {
      io.execute { runConnect(attempt, host, port, onResult) }
    } catch (_: RejectedExecutionException) {
      synchronized(lock) { if (pendingConnect === attempt) pendingConnect = null }
      closeQuietly(attempt.socket)
      onResult(ConnectResult.Failed("Signaling transport has been released"))
    }
  }

  private fun runConnect(
    attempt: PendingConnect,
    host: String,
    port: Int,
    onResult: (ConnectResult) -> Unit,
  ) {
    val socket = attempt.socket
    val failure: Exception? =
      try {
        val address = InetAddress.getByName(host)
        prepareClientSocket(socket, address)
        configure(socket)
        socket.connect(InetSocketAddress(address, port), config.connectTimeoutMs)
        null
      } catch (e: IOException) {
        e
      } catch (e: RuntimeException) { // SecurityException, IllegalArgumentException
        e
      }

    var connection: SignalingConnection? = null
    val cancelled: Boolean
    synchronized(lock) {
      if (pendingConnect === attempt) pendingConnect = null
      cancelled = attempt.cancelled || released
      if (failure == null && !cancelled && current == null) {
        connection = newConnection(socket, PeerRole.CLIENT)
        current = connection
      }
    }
    val established = connection
    when {
      established != null ->
        onResult(
          if (established.start()) ConnectResult.Connected
          else ConnectResult.Failed("Connection was closed before it was established")
        )
      cancelled -> {
        closeQuietly(socket)
        onResult(ConnectResult.Failed("Connection attempt was cancelled"))
      }
      failure != null -> {
        closeQuietly(socket)
        onResult(ConnectResult.Failed("Could not connect to $host:$port: ${describeError(failure)}"))
      }
      else -> { // an incoming peer took the slot while we were connecting
        closeQuietly(socket)
        onResult(ConnectResult.AlreadyConnected)
      }
    }
  }

  // ---- Both roles ------------------------------------------------------------------------------

  /**
   * Sends one line. [done] gets true once it was written and flushed, false when there is no open
   * peer (or it is not [connectionId], when given) or the line would break the framing.
   */
  fun send(data: String, connectionId: Int? = null, done: (Boolean) -> Unit = {}) {
    if (data == SignalingConnection.HEARTBEAT || data.indexOf('\n') >= 0 || data.indexOf('\r') >= 0) {
      Log.w(TAG, "Refusing to send a line that would break the framing")
      done(false)
      return
    }
    val bytes = (data + "\n").toByteArray(Charsets.UTF_8)
    if (bytes.size - 1 > config.maxLineBytes) {
      Log.w(TAG, "Refusing to send a ${bytes.size}-byte line")
      done(false)
      return
    }
    val connection =
      synchronized(lock) { current?.takeIf { connectionId == null || it.id == connectionId } }
    if (connection == null) done(false) else connection.send(bytes, done)
  }

  /**
   * Cancels an in-flight [connect] and closes the current peer with reason `local` (gracefully:
   * lines already accepted by [send] are still delivered). No peer means no event.
   *
   * @param onlyRole restricts the effect to connections of that role.
   * @param connectionId restricts the effect to that connection (an in-flight connect is kept).
   */
  fun disconnect(onlyRole: PeerRole? = null, connectionId: Int? = null) {
    var attempt: PendingConnect? = null
    var connection: SignalingConnection?
    synchronized(lock) {
      if (connectionId == null && (onlyRole == null || onlyRole == PeerRole.CLIENT)) {
        attempt = pendingConnect
        attempt?.cancelled = true
        pendingConnect = null
      }
      connection =
        current?.takeIf {
          (onlyRole == null || it.role == onlyRole) && (connectionId == null || it.id == connectionId)
        }
    }
    attempt?.let { closeQuietly(it.socket) } // aborts a blocking connect()
    connection?.close(DisconnectReason.LOCAL, "Connection closed locally")
  }

  /** Stops everything for good (module teardown). Threads finish within the configured bounds. */
  fun release() {
    synchronized(lock) { released = true }
    stopServer()
    disconnect()
    io.shutdown()
    timer.shutdown()
  }

  private fun createConnection(socket: Socket, role: PeerRole): SignalingConnection? =
    try {
      configure(socket)
      newConnection(socket, role)
    } catch (e: SocketException) {
      Log.w(TAG, "Could not configure peer socket: ${describeError(e)}")
      closeQuietly(socket)
      null
    }

  private fun newConnection(socket: Socket, role: PeerRole) =
    SignalingConnection(socket, role, config, listener, timer, describeError, eventLock, ::onConnectionClosed)

  @Throws(SocketException::class)
  private fun configure(socket: Socket) {
    socket.tcpNoDelay = true
    // Any bytes reset this; the peer sends a heartbeat every 2 s, so 6 s of silence is death.
    socket.soTimeout = config.peerTimeoutMs
  }

  private fun onConnectionClosed(connection: SignalingConnection) {
    synchronized(lock) { if (current === connection) current = null }
  }

  private companion object {
    const val ACCEPT_BACKLOG = 4
    const val MIN_ACCEPT_BACKOFF_MS = 100L
    const val MAX_ACCEPT_BACKOFF_MS = 2_000L
    val BUSY_LINE = "{\"t\":\"busy\"}\n".toByteArray(Charsets.UTF_8)
  }
}
