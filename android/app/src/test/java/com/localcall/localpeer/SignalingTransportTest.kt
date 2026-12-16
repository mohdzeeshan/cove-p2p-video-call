package com.localcall.localpeer

import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises the real transport over loopback sockets, with shortened timings. */
class SignalingTransportTest {
  private class Recorder : SignalingTransport.Listener {
    val events = LinkedBlockingQueue<String>()

    /** Connection id of every event, in order, for tests that care about identity. */
    val ids = LinkedBlockingQueue<Int>()

    override fun onConnected(connectionId: Int, remoteAddress: String) {
      ids.add(connectionId)
      events.add("connected")
    }

    override fun onMessage(connectionId: Int, data: String) {
      ids.add(connectionId)
      events.add("message:$data")
    }

    override fun onDisconnected(connectionId: Int, reason: DisconnectReason, message: String) {
      ids.add(connectionId)
      events.add("disconnected:${reason.wire}")
    }

    fun next(timeoutMs: Long = 3_000): String? = events.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun assertQuietFor(ms: Long) = assertNull("unexpected event", events.poll(ms, TimeUnit.MILLISECONDS))
  }

  /** A hand-driven peer that speaks the wire format directly. */
  private class RawPeer(val socket: Socket) : Closeable {
    val reader: LineReader

    init {
      socket.soTimeout = 3_000
      reader = LineReader(socket.getInputStream(), 1 shl 20)
    }

    fun send(line: String) {
      socket.getOutputStream().apply {
        write((line + "\n").toByteArray(Charsets.UTF_8))
        flush()
      }
    }

    /** Next line that is not a heartbeat, or null at EOF. */
    fun readMessage(): String? {
      while (true) {
        val line = reader.readLine() ?: return null
        if (line != "#") return line
      }
    }

    override fun close() = socket.close()
  }

  private val fast =
    SignalingTransport.Config(
      heartbeatIntervalMs = 100,
      peerTimeoutMs = 600,
      connectTimeoutMs = 2_000,
      closeGraceMs = 500,
      busyLingerMs = 500,
    )
  private val recorder = Recorder()
  private val closeables = mutableListOf<Closeable>()
  private val transports = mutableListOf<SignalingTransport>()

  private fun transport(config: SignalingTransport.Config = fast) =
    SignalingTransport(recorder, config).also { transports += it }

  private fun rawClient(port: Int) =
    RawPeer(Socket(InetAddress.getLoopbackAddress(), port)).also { closeables += it }

  private fun rawServer() =
    ServerSocket(0, 4, InetAddress.getLoopbackAddress()).also { closeables += it }

  private fun connectAndWait(t: SignalingTransport, port: Int): ConnectResult {
    val result = LinkedBlockingQueue<ConnectResult>()
    t.connect(InetAddress.getLoopbackAddress().hostAddress!!, port) { result.add(it) }
    return result.poll(5, TimeUnit.SECONDS)!!
  }

  private fun sendAndWait(t: SignalingTransport, data: String): Boolean {
    val result = LinkedBlockingQueue<Boolean>()
    t.send(data) { result.add(it) }
    return result.poll(5, TimeUnit.SECONDS)!!
  }

  /** Asserts silence for [ms] while [peer] heartbeats (a raw peer has no heartbeat of its own). */
  private fun assertQuietWhileAlive(peer: RawPeer, ms: Long) {
    val end = System.nanoTime() + ms * 1_000_000
    while (System.nanoTime() < end) {
      peer.send("#")
      recorder.assertQuietFor(150)
    }
  }

  @After
  fun tearDown() {
    transports.forEach { it.release() }
    closeables.forEach { runCatching { it.close() } }
  }

  @Test
  fun hostDeliversMessagesFiltersHeartbeatsAndSendsItsOwn() {
    val host = transport()
    val peer = rawClient(host.startServer())
    assertEquals("connected", recorder.next())

    peer.send("#")
    peer.send("")
    peer.send("{\"t\":\"hello\"}")
    assertEquals("message:{\"t\":\"hello\"}", recorder.next())

    assertEquals("#", peer.reader.readLine()) // our heartbeat arrives on its own
    assertTrue(sendAndWait(host, "{\"t\":\"welcome\"}"))
    assertEquals("{\"t\":\"welcome\"}", peer.readMessage())
  }

  @Test
  fun extraClientGetsBusyAndCleanEofWhileFirstStaysConnected() {
    val host = transport(fast.copy(replaceSameAddressPeer = false))
    val port = host.startServer()
    val first = rawClient(port)
    assertEquals("connected", recorder.next())

    val second = rawClient(port)
    second.send("{\"t\":\"hello\"}") // unread input on the host side must not turn FIN into RST
    assertEquals("{\"t\":\"busy\"}", second.reader.readLine())
    assertNull(second.reader.readLine()) // clean EOF

    first.send("{\"t\":\"still-here\"}")
    assertEquals("message:{\"t\":\"still-here\"}", recorder.next())
  }

  @Test
  fun clientTransportSeesBusyMessageBeforeDisconnected() {
    val host = transport(fast.copy(replaceSameAddressPeer = false))
    val port = host.startServer()
    rawClient(port)
    assertEquals("connected", recorder.next())

    val clientEvents = Recorder()
    val client = SignalingTransport(clientEvents, fast).also { transports += it }
    val result = LinkedBlockingQueue<ConnectResult>()
    client.connect(InetAddress.getLoopbackAddress().hostAddress!!, port) { result.add(it) }
    assertEquals(ConnectResult.Connected, result.poll(5, TimeUnit.SECONDS))
    assertEquals("connected", clientEvents.next())
    assertEquals("message:{\"t\":\"busy\"}", clientEvents.next())
    assertEquals("disconnected:remote", clientEvents.next())
    recorder.assertQuietFor(200) // the host's real peer is unaffected
  }

  @Test
  fun reconnectFromSameAddressReplacesStaleConnection() {
    val host = transport()
    val port = host.startServer()
    rawClient(port)
    assertEquals("connected", recorder.next())

    val again = rawClient(port)
    assertEquals("disconnected:remote", recorder.next())
    assertEquals("connected", recorder.next())
    again.send("{\"t\":\"hello\",\"resume\":true}")
    assertEquals("message:{\"t\":\"hello\",\"resume\":true}", recorder.next())
  }

  @Test
  fun silentPeerTimesOut() {
    val host = transport()
    rawClient(host.startServer()) // never writes anything
    assertEquals("connected", recorder.next())
    assertEquals("disconnected:timeout", recorder.next())
    assertFalse(sendAndWait(host, "{}"))
  }

  @Test
  fun heartbeatsKeepAnIdleConnectionAlive() {
    // Two real transports, so both sides send heartbeats (they share the recorder).
    val host = transport()
    val client = transport()
    assertEquals(ConnectResult.Connected, connectAndWait(client, host.startServer()))
    assertEquals(listOf("connected", "connected"), listOf(recorder.next(), recorder.next()))
    // Idle except for heartbeats, well past the 600 ms dead-peer timeout: nothing may die.
    recorder.assertQuietFor(1_500)
    assertTrue(sendAndWait(client, "{\"t\":\"hello\"}"))
    assertEquals("message:{\"t\":\"hello\"}", recorder.next())
  }

  @Test
  fun localDisconnectStillDeliversLinesAlreadyAcceptedThenClosesCleanly() {
    val host = transport()
    val peer = rawClient(host.startServer())
    assertEquals("connected", recorder.next())

    val sent = LinkedBlockingQueue<Boolean>()
    host.send("{\"t\":\"bye\"}") { sent.add(it) }
    host.disconnect() // immediately, without waiting for the send
    assertEquals("disconnected:local", recorder.next())

    assertEquals("{\"t\":\"bye\"}", peer.readMessage())
    assertNull(peer.reader.readLine()) // FIN, not a reset
    assertEquals(true, sent.poll(3, TimeUnit.SECONDS))
    assertFalse(sendAndWait(host, "{}"))
    recorder.assertQuietFor(300)
  }

  @Test
  fun messageBeforeRemoteCloseIsEmittedBeforeDisconnected() {
    val host = transport()
    val peer = rawClient(host.startServer())
    assertEquals("connected", recorder.next())

    peer.send("{\"t\":\"bye\"}")
    peer.socket.shutdownOutput()
    assertEquals("message:{\"t\":\"bye\"}", recorder.next())
    assertEquals("disconnected:remote", recorder.next())
  }

  @Test
  fun clientConnectsReceivesAndReportsRemoteClose() {
    val server = rawServer()
    val client = transport()
    assertEquals(ConnectResult.Connected, connectAndWait(client, server.localPort))
    val hostSide = RawPeer(server.accept()).also { closeables += it }
    assertEquals("connected", recorder.next())

    assertEquals(ConnectResult.AlreadyConnected, connectAndWait(client, server.localPort))

    hostSide.send("{\"t\":\"welcome\"}")
    assertEquals("message:{\"t\":\"welcome\"}", recorder.next())
    hostSide.socket.shutdownOutput()
    assertEquals("disconnected:remote", recorder.next())

    // The dead socket no longer counts as connected.
    assertEquals(ConnectResult.Connected, connectAndWait(client, server.localPort))
    assertEquals("connected", recorder.next())
  }

  @Test
  fun staleConnectionCannotEmitForItsSuccessor() {
    val server = rawServer()
    val client = transport()
    assertEquals(ConnectResult.Connected, connectAndWait(client, server.localPort))
    val oldHostSide = RawPeer(server.accept()).also { closeables += it }
    assertEquals("connected", recorder.next())

    client.disconnect()
    assertEquals("disconnected:local", recorder.next())
    assertEquals(ConnectResult.Connected, connectAndWait(client, server.localPort))
    val newHostSide = RawPeer(server.accept()).also { closeables += it }
    assertEquals("connected", recorder.next())

    // The old socket's late traffic and close must not surface as events of the new connection.
    runCatching { oldHostSide.send("{\"t\":\"late\"}") }
    oldHostSide.close()
    assertQuietWhileAlive(newHostSide, 1_000)

    newHostSide.send("{\"t\":\"fresh\"}")
    assertEquals("message:{\"t\":\"fresh\"}", recorder.next())
  }

  @Test
  fun connectFailureIsReportedWithoutEvents() {
    val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
    val result = connectAndWait(transport(), port)
    assertTrue(result is ConnectResult.Failed)
    recorder.assertQuietFor(200)
  }

  @Test
  fun disconnectWithoutPeerIsSilentAndSendResolvesFalse() {
    val t = transport()
    t.disconnect()
    t.stopServer()
    assertFalse(sendAndWait(t, "{}"))
    recorder.assertQuietFor(200)
  }

  @Test
  fun refusesLinesThatWouldBreakFraming() {
    val host = transport()
    rawClient(host.startServer())
    assertEquals("connected", recorder.next())
    assertFalse(sendAndWait(host, "a\nb"))
    assertFalse(sendAndWait(host, "a\rb"))
    assertFalse(sendAndWait(host, "#"))
    assertTrue(sendAndWait(host, "{}"))
  }

  @Test
  fun concurrentSendsAndHeartbeatsNeverInterleave() {
    val host = transport(fast.copy(heartbeatIntervalMs = 1))
    val peer = rawClient(host.startServer())
    assertEquals("connected", recorder.next())

    val threads = 8
    val perThread = 100
    val expected = Collections.synchronizedSet(HashSet<String>())
    val results = LinkedBlockingQueue<Boolean>()
    val go = CountDownLatch(1)
    val workers =
      (0 until threads).map { t ->
        Thread {
          go.await()
          repeat(perThread) { i ->
            val line = "{\"t\":\"ice\",\"id\":\"$t-$i\",\"pad\":\"${"x".repeat(2_000)}\"}"
            expected += line
            host.send(line) { results.add(it) }
          }
        }.apply { start() }
      }
    go.countDown()
    workers.forEach { it.join() }

    val received = HashSet<String>()
    while (received.size < threads * perThread) {
      val line = peer.readMessage() ?: break
      assertTrue("corrupted line: ${line.take(80)}", line in expected)
      received += line
    }
    assertEquals(expected.size, received.size)
    repeat(threads * perThread) { assertEquals(true, results.poll(5, TimeUnit.SECONDS)) }
  }

  @Test
  fun stopServerKeepsNothingListening() {
    val host = transport()
    val port = host.startServer()
    host.stopServer()
    val refused = runCatching { Socket().use { it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 500) } }
    assertTrue(refused.isFailure)
    // And a new server can be started afterwards.
    assertTrue(host.startServer() > 0)
  }
  @Test
  fun preferredPortIsUsedWhenFreeAndFallsBackWhenTaken() {
    val free = ServerSocket(0).use { it.localPort }
    val first = transport(fast.copy(preferredPort = free))
    assertEquals(free, first.startServer())

    // The port is now taken by `first`: a second server must still start, on another port.
    val second = transport(fast.copy(preferredPort = free))
    val fallback = second.startServer()
    assertTrue(fallback > 0)
    assertTrue(fallback != free)
  }

  @Test
  fun eventsCarryConnectionIdsAndTargetedOperationsIgnoreOtherConnections() {
    val host = transport()
    val port = host.startServer()
    val first = rawClient(port)
    assertEquals("connected", recorder.next())
    val firstId = recorder.ids.poll(1, TimeUnit.SECONDS)!!

    // Same address: the new socket replaces the old one, with a new id.
    val second = rawClient(port)
    assertEquals("disconnected:remote", recorder.next())
    assertEquals(firstId, recorder.ids.poll(1, TimeUnit.SECONDS))
    assertEquals("connected", recorder.next())
    val secondId = recorder.ids.poll(1, TimeUnit.SECONDS)!!
    assertTrue(secondId != firstId)

    // Operations aimed at the replaced connection must not touch its successor.
    val stale = LinkedBlockingQueue<Boolean>()
    host.send("{\"t\":\"stale\"}", firstId) { stale.add(it) }
    assertEquals(false, stale.poll(3, TimeUnit.SECONDS))
    host.disconnect(connectionId = firstId)
    assertQuietWhileAlive(second, 400)

    val fresh = LinkedBlockingQueue<Boolean>()
    host.send("{\"t\":\"fresh\"}", secondId) { fresh.add(it) }
    assertEquals(true, fresh.poll(3, TimeUnit.SECONDS))
    assertEquals("{\"t\":\"fresh\"}", second.readMessage())
    first.close()
  }
}
