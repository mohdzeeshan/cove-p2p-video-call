package com.localcall.call

import com.localcall.localpeer.ConnectResult
import com.localcall.localpeer.ControlLoop
import com.localcall.localpeer.DisconnectReason
import com.localcall.localpeer.SignalingTransport
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Two controllers on their own threads, talking over the real SignalingTransport on loopback
 * sockets (media and NSD are fakes). Covers what the in-memory network cannot: real framing,
 * heartbeats, connection ids and same-address replacement on a reconnect.
 */
class LoopbackCallTest {
  private class Side(name: String) {
    val loop = ControlLoop("test-$name")
    val scheduler =
      object : CallScheduler {
        override fun post(task: () -> Unit) {
          loop.post(task)
        }

        override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
          val future = loop.schedule(delayMs, task)
          return Cancellable { future?.cancel(false) }
        }

        override fun monotonicMs() = System.nanoTime() / 1_000_000

        override fun wallClockMs() = System.currentTimeMillis()
      }
    val media = FakeMedia(scheduler)
    val device = FakeDevice(scheduler, "127.0.0.1")
    val discovery = FakeDiscovery(scheduler)
    val output = RecordingOutput()
    lateinit var controller: CallController
    val transport =
      SignalingTransport(
        object : SignalingTransport.Listener {
          override fun onConnected(connectionId: Int, remoteAddress: String) {
            loop.post { controller.onSignalingConnected(connectionId, remoteAddress) }
          }

          override fun onMessage(connectionId: Int, data: String) {
            loop.post { controller.onSignalingMessage(connectionId, data) }
          }

          override fun onDisconnected(connectionId: Int, reason: DisconnectReason, message: String) {
            loop.post { controller.onSignalingDisconnected(connectionId, reason.wire, message) }
          }
        }
      )
    val port =
      object : SignalingPort {
        override fun startServer() = transport.startServer()

        override fun stopServer() = transport.stopServer()

        override fun connect(host: String, port: Int, onResult: (ConnectOutcome) -> Unit) =
          transport.connect(host, port) { result ->
            val outcome =
              when (result) {
                ConnectResult.Connected -> ConnectOutcome.Connected
                ConnectResult.AlreadyConnected -> ConnectOutcome.AlreadyConnected
                is ConnectResult.Failed -> ConnectOutcome.Failed(result.message)
              }
            loop.post { onResult(outcome) }
          }

        override fun send(connectionId: Int, line: String) = transport.send(line, connectionId)

        override fun close(connectionId: Int?) = transport.disconnect(connectionId = connectionId)
      }

    init {
      onLoop {
        controller = CallController(scheduler, port, discovery, media, device, output, FakeRinger(), FakeUi(scheduler))
        controller.onNetworkChanged(device.networkState)
      }
    }

    fun <T> onLoop(block: () -> T): T {
      val latch = CountDownLatch(1)
      var result: Result<T>? = null
      loop.post {
        result = runCatching(block)
        latch.countDown()
      }
      assertTrue("loop stalled", latch.await(5, TimeUnit.SECONDS))
      return result!!.getOrThrow()
    }

    fun <T> call(block: CallController.(Reply<T>) -> Unit): Captured<T> {
      val reply = Captured<T>()
      onLoop { controller.block(reply) }
      return reply
    }

    val phase: Phase
      get() = onLoop { controller.snapshot().phase }

    fun awaitPhase(expected: Phase, timeoutMs: Long = 10_000) {
      val deadline = System.nanoTime() + timeoutMs * 1_000_000
      while (System.nanoTime() < deadline) {
        if (phase == expected) return
        Thread.sleep(20)
      }
      fail("expected $expected, still $phase")
    }

    fun <T> await(reply: Captured<T>, timeoutMs: Long = 10_000): Captured<T> {
      val deadline = System.nanoTime() + timeoutMs * 1_000_000
      while (System.nanoTime() < deadline) {
        if (onLoop { reply.settled } > 0) return reply
        Thread.sleep(20)
      }
      fail("no answer")
      return reply
    }

    fun close() {
      onLoop { controller.shutdownNow() }
      transport.release()
      loop.shutdown()
    }
  }

  private val host = Side("host")
  private val client = Side("client")

  @After
  fun tearDown() {
    client.close()
    host.close()
  }

  @Test
  fun joinCallEndReconnectAndLeaveOverRealSockets() {
    host.device.networkState = NetworkState(true, "127.0.0.1")
    // Port 0 in the transport config means "any free port" here; production prefers 47800.
    val hosting = host.await(host.call<ServerInfo> { startLocalServer("Alice", it) })
    assertTrue(hosting.toString(), hosting.resolved)
    val info = hosting.value!!

    val join = client.await(client.call<Unit> { connectToHost("127.0.0.1", info.port, info.roomId.lowercase(), "Bob", it) })
    assertTrue(join.toString(), join.resolved)
    host.awaitPhase(Phase.JOINED)

    // Ring, accept, connect.
    assertTrue(client.call<Unit> { startVideoCall(it) }.resolved)
    host.awaitPhase(Phase.INCOMING)
    assertTrue(host.call<Unit> { acceptCall(it) }.resolved)
    client.awaitPhase(Phase.NEGOTIATING)
    host.onLoop { host.media.ice(IceState.CONNECTED) }
    client.onLoop { client.media.ice(IceState.CONNECTED) }
    host.awaitPhase(Phase.IN_CALL)
    client.awaitPhase(Phase.IN_CALL)
    assertTrue(client.onLoop { client.media.commands.contains("acceptOffer offer-1") })

    // The host's socket dies under it: both reconnect, and the call resumes with an ICE restart.
    host.onLoop { host.media.ice(IceState.DISCONNECTED) }
    client.onLoop { client.media.ice(IceState.DISCONNECTED) }
    host.transport.disconnect()
    client.awaitPhase(Phase.RECONNECTING)
    val deadline = System.nanoTime() + 10_000_000_000
    while (!client.onLoop { client.media.commands.contains("acceptOffer offer-2") }) {
      assertTrue("no restart offer", System.nanoTime() < deadline)
      Thread.sleep(20)
    }
    assertTrue(host.onLoop { host.media.commands.contains("createOffer restart=true") })
    host.onLoop { host.media.ice(IceState.CONNECTED) }
    client.onLoop { client.media.ice(IceState.CONNECTED) }
    host.awaitPhase(Phase.IN_CALL)
    client.awaitPhase(Phase.IN_CALL)

    // End from the client: both stay in the room.
    assertTrue(client.call<Unit> { endCall(it) }.resolved)
    host.awaitPhase(Phase.JOINED)
    assertEquals(Phase.JOINED, client.phase)
    assertTrue(host.onLoop { host.media.live.isEmpty() && !host.device.audioActive })

    // Leave: no reconnect.
    assertTrue(client.call<Unit> { disconnectFromHost(it) }.resolved)
    host.awaitPhase(Phase.HOSTING)
    assertEquals(Phase.IDLE, client.phase)
    assertTrue(host.onLoop { host.output.kinds().contains("peer-left") })
    Thread.sleep(1_000)
    assertEquals(Phase.HOSTING, host.phase)
    assertEquals(Phase.IDLE, client.phase)
  }
}
