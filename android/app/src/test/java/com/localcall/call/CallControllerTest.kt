package com.localcall.call

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Two CallControllers back to back over the in-memory network (CallTestHarness.kt), with the
 * real protocol codec and the default timings of the spec (45 s ring, 30 s window, backoff
 * 0.5/1/2/4 s).
 */
class CallControllerTest {
  private lateinit var clock: VirtualScheduler
  private lateinit var net: FakeNetwork
  private lateinit var host: Phone
  private lateinit var client: Phone

  @Before
  fun setUp() {
    clock = VirtualScheduler()
    net = FakeNetwork(clock)
    host = Phone("host", "192.168.1.10", net, clock)
    client = Phone("client", "192.168.1.20", net, clock)
  }

  // ---- Helpers -----------------------------------------------------------------------------

  private fun startHosting(name: String = "Alice"): ServerInfo {
    val reply = host.call<ServerInfo> { startLocalServer(name, it) }
    assertTrue(reply.toString(), reply.resolved)
    return reply.value!!
  }

  private fun join(roomId: String, port: Int = 47800, phone: Phone = client): Captured<Unit> =
    phone.call { connectToHost(host.address, port, roomId, "Bob", it) }

  private fun joinRoom(): ServerInfo {
    val info = startHosting()
    val reply = join(info.roomId.lowercase()) // room ids compare case-insensitively
    assertTrue(reply.toString(), reply.resolved)
    assertEquals(Phase.JOINED, host.phase)
    assertEquals(Phase.JOINED, client.phase)
    return info
  }

  private fun ring() {
    assertTrue(client.call<Unit> { startVideoCall(it) }.resolved)
    assertEquals(Phase.OUTGOING, client.phase)
    assertEquals(Phase.INCOMING, host.phase)
  }

  private fun connectCall() {
    ring()
    assertTrue(host.call<Unit> { acceptCall(it) }.resolved)
    assertEquals(Phase.NEGOTIATING, host.phase)
    assertEquals(Phase.NEGOTIATING, client.phase)
    host.media.ice(IceState.CONNECTED)
    client.media.ice(IceState.CONNECTED)
    clock.runUntilIdle()
    assertEquals(Phase.IN_CALL, host.phase)
    assertEquals(Phase.IN_CALL, client.phase)
  }

  private fun assertCallReleased(phone: Phone) {
    assertTrue("${phone.name}: media still live", phone.media.live.isEmpty())
    assertFalse("${phone.name}: audio still in call mode", phone.device.audioActive)
    assertFalse("${phone.name}: foreground service still running", phone.device.serviceRunning)
    val s = phone.state
    assertFalse(s.callActive)
    assertFalse(s.hasLocalVideo)
    assertFalse(s.hasRemoteVideo)
    assertEquals(0L, s.callStartedAtMs)
  }

  private fun currentLink(): FakeNetwork.Link = host.endpoint.linkWith(client.endpoint)!!

  // ---- Hosting and joining -----------------------------------------------------------------

  @Test
  fun hostingPublishesAddressPortAndAdvertisesRoom() {
    val info = startHosting()
    assertTrue(info.roomId.matches(Regex("[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{6}")))
    assertEquals(47800, info.port)
    assertEquals("192.168.1.10", info.address)
    assertEquals("Alice", info.serviceName)
    val (name, port, txt) = host.discovery.advertised.single()
    assertEquals("Alice" to 47800, name to port)
    assertEquals(mapOf("room" to info.roomId, "v" to "2"), txt)
    // The first published snapshot in 'hosting' already carries the address and port.
    val firstHosting = host.output.states.first { it.phase == Phase.HOSTING }
    assertEquals("192.168.1.10", firstHosting.localAddress)
    assertEquals(47800, firstHosting.port)
    assertEquals(Role.HOST, firstHosting.role)
    assertEquals(info.roomId, firstHosting.roomId)
  }

  @Test
  fun nsdFailureStillResolvesWithAnErrorNotice() {
    host.discovery.advertiseFailure = "NSD registration failed: internal error"
    val reply = host.call<ServerInfo> { startLocalServer("Alice", it) }
    assertTrue(reply.resolved)
    assertEquals(Phase.HOSTING, host.phase)
    assertEquals(listOf("error"), host.output.kinds())
    // Manual entry still works.
    assertTrue(join(reply.value!!.roomId).resolved)
  }

  @Test
  fun hostingFailuresReject() {
    host.endpoint.bindFailure = IOException("EADDRINUSE")
    assertEquals("E_IO", host.call<ServerInfo> { startLocalServer("A", it) }.code)
    assertEquals(Phase.IDLE, host.phase)
    host.endpoint.bindFailure = null
    host.device.localNetworkDenied = true
    assertEquals("E_PERMISSION", host.call<ServerInfo> { startLocalServer("A", it) }.code)
    host.device.localNetworkDenied = false
    startHosting()
    assertEquals("E_STATE", host.call<ServerInfo> { startLocalServer("A", it) }.code)
  }

  @Test
  fun joinSucceedsCaseInsensitivelyAndBothSidesKnowEachOther() {
    val info = joinRoom()
    assertEquals("Bob", host.state.peerName)
    assertEquals("192.168.1.20", host.state.peerAddress)
    assertEquals("Alice", client.state.peerName)
    assertEquals("Alice", client.state.serviceName)
    assertEquals(info.roomId, client.state.roomId)
    assertEquals(Role.CLIENT, client.state.role)
    assertEquals(listOf("peer-joined"), host.output.kinds())
    val join = client.sentMessages().first() as SignalMessage.Join
    assertEquals(2, join.v)
    assertFalse(join.resume)
    assertEquals(16, join.sessionId.length)
  }

  @Test
  fun wrongRoomIsRejectedAndTheHostKeepsHosting() {
    startHosting()
    val reply = join("ZZZZZZ")
    assertEquals("E_ROOM", reply.code)
    assertEquals(Phase.IDLE, client.phase)
    assertEquals(Role.NONE, client.state.role)
    assertEquals(Phase.HOSTING, host.phase)
    assertEquals(listOf("join-rejected"), host.sentTypes())
    // The slot is still free: the right room id works afterwards.
    assertTrue(join(host.state.roomId).resolved)
  }

  @Test
  fun emptyRoomIdIsRefusedBeforeConnecting() {
    startHosting()
    assertEquals("E_ROOM", join("  ").code)
    assertTrue(client.endpoint.connectAttemptTimes.isEmpty())
  }

  @Test
  fun versionMismatchIsRejectedBothWays() {
    val info = startHosting()
    // An old client speaking v1.
    val old = RawPeer(net, "192.168.1.30")
    old.endpoint.connect(host.address, 47800) {}
    clock.runUntilIdle()
    old.send("""{"t":"join","v":1,"roomId":"${info.roomId}","name":"Old","sessionId":"abc"}""")
    clock.runUntilIdle()
    assertEquals(listOf(SignalMessage.JoinRejected(RejectReason.VERSION)), old.received.map { SignalCodec.decode(it) })
    assertTrue(old.events.contains("disconnected:remote"))
    assertEquals(Phase.HOSTING, host.phase)

    // A host answering with another version.
    val future = RawPeer(net, "192.168.1.40")
    future.endpoint.preferredPort = 50000
    future.endpoint.startServer()
    val reply = client.call<Unit> { connectToHost("192.168.1.40", 50000, "ABCDEF", "Bob", it) }
    assertEquals(null, reply.code) // still waiting for the answer
    future.send("""{"t":"joined","v":3,"name":"Future","roomId":"ABCDEF","callActive":false}""")
    clock.runUntilIdle()
    assertEquals("E_VERSION", reply.code)
    assertEquals(Phase.IDLE, client.phase)
  }

  @Test
  fun secondDeviceGetsBusy() {
    val info = joinRoom()
    val third = Phone("third", "192.168.1.30", net, clock)
    val reply = third.call<Unit> { connectToHost(host.address, 47800, info.roomId, "Carol", it) }
    assertEquals("E_BUSY", reply.code)
    assertEquals(Phase.IDLE, third.phase)
    assertEquals(Phase.JOINED, host.phase)
    assertEquals("Bob", host.state.peerName)
  }

  @Test
  fun slotStaysReservedForADroppedClientDuringItsWindow() {
    val info = joinRoom()
    net.drop(currentLink(), hostNoticesAfterMs = 0, clientNoticesAfterMs = null)
    client.endpoint.reachable = false // the client is gone for now
    clock.runUntilIdle()
    assertEquals(Phase.RECONNECTING, host.phase)
    val third = Phone("third", "192.168.1.30", net, clock)
    assertEquals("E_BUSY", third.call<Unit> { connectToHost(host.address, 47800, info.roomId, "Carol", it) }.code)
  }

  @Test
  fun unansweredJoinTimesOut() {
    val silent = RawPeer(net, "192.168.1.40")
    silent.endpoint.preferredPort = 50000
    silent.endpoint.startServer()
    val reply = client.call<Unit> { connectToHost("192.168.1.40", 50000, "ABCDEF", "Bob", it) }
    clock.advanceBy(8_000)
    assertEquals("E_CONNECT", reply.code)
    assertEquals(Phase.IDLE, client.phase)
  }

  @Test
  fun unreachableHostRejectsConnect() {
    val reply = client.call<Unit> { connectToHost("192.168.1.99", 47800, "ABCDEF", "Bob", it) }
    assertEquals("E_CONNECT", reply.code)
    assertEquals(Phase.IDLE, client.phase)
    client.device.localNetworkDenied = true
    assertEquals("E_PERMISSION", client.call<Unit> { connectToHost("192.168.1.99", 47800, "ABCDEF", "B", it) }.code)
  }

  @Test
  fun disconnectFromHostAbortsAConnectInFlight() {
    startHosting()
    val connect = Captured<Unit>()
    val disconnect = Captured<Unit>()
    clock.post { client.controller.connectToHost(host.address, 47800, host.state.roomId, "Bob", connect) }
    clock.post { client.controller.disconnectFromHost(disconnect) }
    clock.runUntilIdle()
    assertTrue(disconnect.resolved)
    assertEquals("E_STATE", connect.code)
    assertEquals(1, connect.settled)
    assertEquals(Phase.IDLE, client.phase)
    assertEquals(Phase.HOSTING, host.phase)
  }

  // ---- Calls -------------------------------------------------------------------------------

  @Test
  fun ringAcceptAndConnect() {
    joinRoom()
    ring()
    // The caller sees its own preview while ringing; the callee holds nothing yet.
    assertEquals(1, client.media.live.size)
    assertTrue(client.device.audioActive)
    assertTrue(client.device.serviceRunning)
    assertTrue(host.media.live.isEmpty())
    assertFalse(host.device.serviceRunning)
    assertFalse(client.state.callActive)

    assertTrue(host.call<Unit> { acceptCall(it) }.resolved)
    assertTrue(host.state.callActive)
    assertTrue(client.state.callActive)
    assertTrue(host.device.serviceRunning)
    assertEquals(
      listOf("start mic=true cam=true suspended=false", "openPeer", "createOffer restart=false", "acceptAnswer answer-to-offer-1"),
      host.media.commands,
    )
    assertEquals(
      listOf("start mic=true cam=true suspended=false", "openPeer", "acceptOffer offer-1"),
      client.media.commands,
    )
    host.media.ice(IceState.CONNECTED)
    client.media.ice(IceState.CONNECTED)
    clock.runUntilIdle()
    assertEquals(Phase.IN_CALL, host.phase)
    assertEquals(Phase.IN_CALL, client.phase)
    assertEquals(VirtualScheduler.EPOCH, host.state.callStartedAtMs)
    assertEquals(1, host.device.audioRefreshes) // the mode is re-applied once media flows
    assertEquals("In call with Bob", host.device.serviceTexts.last())
    assertEquals("In call with Alice", client.device.serviceTexts.last())
    assertEquals(
      listOf("join", "call-request", "media", "media", "answer"),
      client.sentTypes(),
    )
  }

  @Test
  fun acceptAndCallNeedPermissions() {
    joinRoom()
    client.device.callPermissions = false
    assertEquals("E_PERMISSION", client.call<Unit> { startVideoCall(it) }.code)
    assertEquals(Phase.JOINED, client.phase)
    client.device.callPermissions = true
    ring()
    host.device.callPermissions = false
    assertEquals("E_PERMISSION", host.call<Unit> { acceptCall(it) }.code)
    assertEquals(Phase.INCOMING, host.phase) // still ringing; the user can grant and accept
    assertTrue(host.media.live.isEmpty())
  }

  @Test
  fun callsRejectWithStateErrorsOutOfPhase() {
    assertEquals("E_STATE", host.call<Unit> { acceptCall(it) }.code)
    assertEquals("E_STATE", host.call<Unit> { rejectCall(it) }.code)
    assertEquals("E_STATE", host.call<Unit> { endCall(it) }.code)
    assertEquals("E_STATE", host.call<Unit> { startVideoCall(it) }.code)
    assertEquals("E_STATE", host.call<Boolean> { toggleMicrophone(it) }.code)
    assertEquals("E_STATE", host.call<Boolean> { toggleCamera(it) }.code)
    assertEquals("E_STATE", host.call<String> { switchCamera(it) }.code)
    assertTrue(host.call<Unit> { stopLocalServer(it) }.resolved) // idempotent
    assertTrue(host.call<Unit> { disconnectFromHost(it) }.resolved)
    assertTrue(host.call<Unit> { shutdown(it) }.resolved)
    joinRoom()
    assertEquals("E_STATE", host.call<Unit> { startVideoCall(it) }.code) // only the client calls
    assertEquals("E_STATE", client.call<Unit> { startDiscovery(it) }.code)
    assertEquals("E_STATE", client.call<ServerInfo> { startLocalServer("x", it) }.code)
    assertEquals("E_STATE", client.call<Unit> { connectToHost("1.2.3.4", 1, "ABCDEF", "x", it) }.code)
  }

  @Test
  fun rejectReturnsBothToJoined() {
    joinRoom()
    ring()
    assertTrue(host.call<Unit> { rejectCall(it) }.resolved)
    assertEquals(Phase.JOINED, host.phase)
    assertEquals(Phase.JOINED, client.phase)
    assertEquals("call-rejected", client.output.kinds().last())
    assertCallReleased(client)
    assertCallReleased(host)
  }

  @Test
  fun cancelReturnsBothToJoined() {
    joinRoom()
    ring()
    assertTrue(client.call<Unit> { endCall(it) }.resolved)
    assertEquals(Phase.JOINED, host.phase)
    assertEquals(Phase.JOINED, client.phase)
    assertEquals("call-cancelled", host.output.kinds().last())
    assertEquals("call-ended-local", client.output.kinds().last())
    assertCallReleased(client)
  }

  @Test
  fun unansweredCallTimesOutAfter45Seconds() {
    joinRoom()
    ring()
    clock.advanceBy(44_999)
    assertEquals(Phase.OUTGOING, client.phase)
    clock.advanceBy(1)
    assertEquals(Phase.JOINED, client.phase)
    assertEquals(Phase.JOINED, host.phase)
    assertEquals("call-unanswered", client.output.kinds().last())
    assertEquals("call-unanswered", host.output.kinds().last())
    assertCallReleased(client)
  }

  @Test
  fun lateCancelIsStillACancelOnTheHost() {
    joinRoom()
    ring()
    clock.advanceBy(43_000)
    assertTrue(client.call<Unit> { endCall(it) }.resolved)
    assertEquals("call-cancelled", host.output.kinds().last())
  }

  @Test
  fun hostEndsCallAndBothReturnToJoined() {
    joinRoom()
    connectCall()
    clock.advanceBy(5_000)
    assertTrue(host.call<Unit> { endCall(it) }.resolved)
    assertEquals(Phase.JOINED, host.phase)
    assertEquals(Phase.JOINED, client.phase)
    assertEquals("call-ended-local", host.output.notices.last().kind.wire)
    assertEquals(5_000, host.output.notices.last().durationMs)
    assertEquals("call-ended-remote", client.output.notices.last().kind.wire)
    assertCallReleased(host)
    assertCallReleased(client)
    // The room stays: the client can call again.
    connectCall()
  }

  @Test
  fun clientEndsCallAndBothReturnToJoined() {
    joinRoom()
    connectCall()
    assertTrue(client.call<Unit> { endCall(it) }.resolved)
    assertEquals(Phase.JOINED, host.phase)
    assertEquals(Phase.JOINED, client.phase)
    assertEquals("call-ended-remote", host.output.kinds().last())
    assertCallReleased(host)
    assertCallReleased(client)
  }

  @Test
  fun candidatesAreHeldUntilTheirSdpIsSentAndQueuedUntilTheRemoteDescription() {
    joinRoom()
    ring()
    host.media.holdSdp = true
    client.media.holdSdp = true
    assertTrue(host.call<Unit> { acceptCall(it) }.resolved)
    // Gathered while the offer is still being created: must not overtake it.
    host.media.localCandidate("h1")
    host.media.localCandidate("h2")
    clock.runUntilIdle()
    assertFalse(host.sentTypes().contains("offer"))
    assertFalse(host.sentTypes().contains("ice"))
    host.media.releaseSdp()
    clock.runUntilIdle()
    val afterOffer = host.sentTypes().dropWhile { it != "offer" }
    assertEquals(listOf("offer", "ice", "ice"), afterOffer)
    // The client is still applying the offer: the candidates wait.
    assertEquals(listOf("start mic=true cam=true suspended=false", "openPeer", "acceptOffer offer-1"), client.media.commands)
    client.media.localCandidate("c1")
    clock.runUntilIdle()
    assertFalse(client.sentTypes().contains("ice"))
    client.media.releaseSdp()
    clock.runUntilIdle()
    assertEquals(
      listOf("acceptOffer offer-1", "addRemoteCandidate h1", "addRemoteCandidate h2"),
      client.media.commands.drop(2),
    )
    assertEquals(listOf("answer", "ice"), client.sentTypes().takeLast(2))
    // The host applies the answer before the client's candidate.
    host.media.releaseSdp()
    clock.runUntilIdle()
    assertEquals(listOf("acceptAnswer answer-to-offer-1", "addRemoteCandidate c1"), host.media.commands.takeLast(2))
  }

  @Test
  fun mediaTogglesReachThePeer() {
    joinRoom()
    connectCall()
    assertEquals(false, client.call<Boolean> { toggleMicrophone(it) }.value)
    assertEquals(false, client.call<Boolean> { toggleCamera(it) }.value)
    assertFalse(host.state.remoteMicEnabled)
    assertFalse(host.state.remoteCameraEnabled)
    assertTrue(client.media.commands.containsAll(listOf("mic false", "camera false front")))
    assertEquals("back", client.call<String> { switchCamera(it) }.value)
    assertEquals(Facing.BACK, client.state.facing)
    assertTrue(client.call<Unit> { setSpeakerOn(false, it) }.resolved)
    assertEquals(false, client.device.speakerOn)
    // Choices reset when the call ends; facing and speaker persist.
    client.call<Unit> { endCall(it) }
    assertTrue(client.state.micEnabled)
    assertTrue(client.state.cameraEnabled)
    assertTrue(host.state.remoteMicEnabled)
    assertEquals(Facing.BACK, client.state.facing)
    assertFalse(client.state.speakerOn)
  }

  @Test
  fun audioInterruptionMutesAndResumes() {
    joinRoom()
    connectCall()
    clock.post { host.controller.onAudioFocusChanged(AudioFocusChange.LOSS_TRANSIENT) }
    clock.runUntilIdle()
    assertTrue(host.state.audioInterrupted)
    assertTrue(host.media.commands.contains("audioSuspended true"))
    assertEquals("audio-interrupted", host.output.kinds().last())
    assertFalse(client.state.remoteMicEnabled)
    assertEquals(Phase.IN_CALL, host.phase)

    clock.post { host.controller.onAudioFocusChanged(AudioFocusChange.GAIN) }
    clock.runUntilIdle()
    assertFalse(host.state.audioInterrupted)
    assertEquals("audio-resumed", host.output.kinds().last())
    assertTrue(client.state.remoteMicEnabled)
    assertTrue(host.state.micEnabled) // the user's choice is untouched

    // Permanent loss: focus is asked for again when the app comes to the foreground.
    clock.post { host.controller.onAppForeground(false) }
    clock.post { host.controller.onAudioFocusChanged(AudioFocusChange.LOSS) }
    clock.runUntilIdle()
    assertTrue(host.state.audioInterrupted)
    clock.post { host.controller.onAppForeground(true) }
    clock.runUntilIdle()
    assertFalse(host.state.audioInterrupted)
    assertEquals("audio-resumed", host.output.kinds().last())
  }

  @Test
  fun focusRefusedAtCallStartStartsInterrupted() {
    joinRoom()
    client.device.focusGranted = false
    ring()
    assertTrue(client.state.audioInterrupted)
    assertTrue(client.media.commands.first().endsWith("suspended=true"))
    assertEquals("audio-interrupted", client.output.kinds().last())
  }

  @Test
  fun foregroundServiceFailureIsReportedAndRetriedOnForeground() {
    joinRoom()
    client.device.serviceFailure = "ForegroundServiceStartNotAllowedException"
    ring()
    assertEquals("error", client.output.kinds().last())
    assertEquals(Phase.OUTGOING, client.phase) // the call goes on
    client.device.serviceFailure = null
    clock.post { client.controller.onAppForeground(true) }
    clock.runUntilIdle()
    assertTrue(client.device.serviceRunning)
  }

  @Test
  fun cameraLostInBackgroundIsRecoveredOnForeground() {
    joinRoom()
    connectCall()
    clock.post { client.controller.onAppForeground(false) }
    client.media.event { onCameraFailure(it, "camera disconnected") }
    clock.runUntilIdle()
    assertFalse(client.state.hasLocalVideo)
    clock.advanceBy(10_000)
    assertFalse(client.media.commands.contains("restartCamera"))
    clock.post { client.controller.onAppForeground(true) }
    clock.runUntilIdle()
    assertTrue(client.media.commands.contains("restartCamera"))
  }

  @Test
  fun mediaEngineFailureEndsTheCallButKeepsTheRoom() {
    joinRoom()
    connectCall()
    host.media.event { onMediaFailure(it, "native library missing") }
    clock.runUntilIdle()
    assertEquals(Phase.JOINED, host.phase)
    assertEquals(Phase.JOINED, client.phase)
    assertEquals("call-failed", host.output.kinds().last())
    assertCallReleased(host)
    assertCallReleased(client)
  }

  // ---- Reconnection ------------------------------------------------------------------------

  @Test
  fun socketDropMidCallResumesWithIceRestart() {
    joinRoom()
    connectCall()
    val callId = host.media.lastCallId
    val startedAt = host.state.callStartedAtMs
    clock.advanceBy(10_000)
    // The client notices at once; the host only at its 6 s heartbeat timeout.
    net.drop(currentLink(), hostNoticesAfterMs = 6_000, clientNoticesAfterMs = 0)
    host.media.ice(IceState.DISCONNECTED)
    client.media.ice(IceState.DISCONNECTED)
    clock.runUntilIdle()
    assertEquals(Phase.RECONNECTING, client.phase)
    assertTrue(client.state.callActive)
    // The client redials at once; the host sees the same address replace its stale socket.
    clock.advanceBy(100)
    val resume = client.sentMessages().filterIsInstance<SignalMessage.Join>().last()
    assertTrue(resume.resume)
    assertEquals((client.sentMessages().first() as SignalMessage.Join).sessionId, resume.sessionId)
    assertTrue(host.sentMessages().contains(SignalMessage.Offer("offer-2", restart = true)))
    assertTrue(host.media.commands.contains("createOffer restart=true"))
    assertTrue(client.media.commands.contains("acceptOffer offer-2"))
    // Media flows again on the same peer connection.
    host.media.ice(IceState.CONNECTED)
    client.media.ice(IceState.CONNECTED)
    clock.runUntilIdle()
    assertEquals(Phase.IN_CALL, host.phase)
    assertEquals(Phase.IN_CALL, client.phase)
    assertEquals(callId, host.media.lastCallId)
    assertEquals(1, host.media.commands.count { it.startsWith("start") })
    assertEquals(startedAt, host.state.callStartedAtMs)
    assertEquals("reconnected", client.output.kinds().last())
    assertEquals("reconnected", host.output.kinds().last())
    assertEquals(1, client.device.serviceStarts) // the call's resources were kept throughout
  }

  @Test
  fun hostNoticesFirstAndClientRedialsWithBackoff() {
    joinRoom()
    connectCall()
    net.drop(currentLink(), hostNoticesAfterMs = 0, clientNoticesAfterMs = 2_000)
    client.endpoint.reachable = false // the client's Wi-Fi is down for a while
    host.media.ice(IceState.DISCONNECTED)
    client.media.ice(IceState.DISCONNECTED)
    clock.advanceBy(2_000)
    assertEquals(Phase.RECONNECTING, host.phase)
    assertEquals(Phase.RECONNECTING, client.phase)
    clock.advanceBy(10_000)
    val attempts = client.endpoint.connectAttemptTimes.drop(1).map { it - 2_000 } // after the initial join
    assertEquals(listOf(0L, 500L, 1_500L, 3_500L, 7_500L), attempts.take(5))
    client.endpoint.reachable = true
    clock.advanceBy(4_000)
    assertEquals(Phase.RECONNECTING, client.phase) // the room is back; the call waits for ICE
    host.media.ice(IceState.CONNECTED)
    client.media.ice(IceState.CONNECTED)
    clock.runUntilIdle()
    assertEquals(Phase.IN_CALL, client.phase)
    assertEquals(Phase.IN_CALL, host.phase)
  }

  @Test
  fun dropWhileJoinedResumes() {
    joinRoom()
    net.drop(currentLink(), hostNoticesAfterMs = 6_000, clientNoticesAfterMs = 0)
    clock.advanceBy(6_000)
    assertTrue(client.output.states.any { it.phase == Phase.RECONNECTING && !it.callActive })
    assertTrue(host.output.states.any { it.phase == Phase.RECONNECTING })
    assertEquals(Phase.JOINED, client.phase)
    assertEquals(Phase.JOINED, host.phase)
    assertEquals("reconnected", client.output.kinds().last())
    // Still one room: the client can call.
    connectCall()
  }

  @Test
  fun rediscoveredHostIsPreferredOverTheLastAddress() {
    val info = joinRoom()
    net.drop(currentLink(), hostNoticesAfterMs = 0, clientNoticesAfterMs = 0)
    host.endpoint.movePort(47801) // e.g. the host's server came back on another port
    clock.advanceBy(2_000)
    assertEquals(Phase.RECONNECTING, client.phase)
    assertTrue(client.discovery.browsing) // rediscovery runs during the window
    // Another room on the LAN must be ignored; ours is recognised by the TXT room id.
    clock.post { client.controller.onHostFound(DiscoveredHost("Alice", host.address, 47802, "OTHER1")) }
    clock.post { client.controller.onHostFound(DiscoveredHost("Alice (2)", host.address, 47801, info.roomId)) }
    clock.runUntilIdle()
    assertEquals(Phase.JOINED, client.phase)
    assertEquals(Phase.JOINED, host.phase)
    assertEquals(47801, client.state.port)
    assertFalse(client.discovery.browsing) // stopped once restored
  }

  @Test
  fun iceFailureWithSocketUpRequestsARestart() {
    joinRoom()
    connectCall()
    client.media.ice(IceState.FAILED)
    clock.runUntilIdle()
    assertEquals(Phase.RECONNECTING, client.phase)
    assertTrue(client.sentTypes().contains("restart-request"))
    assertTrue(host.media.commands.contains("createOffer restart=true"))
    host.media.ice(IceState.CONNECTED)
    client.media.ice(IceState.CONNECTED)
    clock.runUntilIdle()
    assertEquals(Phase.IN_CALL, client.phase)
    assertEquals(Phase.IN_CALL, host.phase)
  }

  @Test
  fun iceDisconnectedHealsWithinGraceWithoutReconnecting() {
    joinRoom()
    connectCall()
    client.media.ice(IceState.DISCONNECTED)
    clock.advanceBy(3_000)
    client.media.ice(IceState.CONNECTED)
    clock.advanceBy(5_000)
    assertEquals(Phase.IN_CALL, client.phase)
    assertFalse(client.output.states.any { it.phase == Phase.RECONNECTING })
    // Disconnected for more than 4 s does trigger it.
    client.media.ice(IceState.DISCONNECTED)
    clock.advanceBy(4_001)
    assertEquals(Phase.RECONNECTING, client.phase)
  }

  @Test
  fun windowExpiryReturnsHostToHostingAndClientToIdle() {
    joinRoom()
    connectCall()
    net.drop(currentLink(), hostNoticesAfterMs = 0, clientNoticesAfterMs = 0)
    client.endpoint.reachable = false
    clock.runUntilIdle()
    clock.advanceBy(29_999)
    assertEquals(Phase.RECONNECTING, client.phase)
    assertEquals(Phase.RECONNECTING, host.phase)
    clock.advanceBy(1)
    assertEquals(Phase.HOSTING, host.phase)
    assertEquals(Phase.IDLE, client.phase)
    assertEquals("connection-lost", host.output.kinds().last())
    assertEquals("connection-lost", client.output.kinds().last())
    assertCallReleased(host)
    assertCallReleased(client)
    assertEquals("", host.state.peerName)
    assertEquals(Role.NONE, client.state.role)
    assertFalse(client.discovery.browsing)
    // The host's room is free again.
    client.endpoint.reachable = true
    assertTrue(join(host.state.roomId).resolved)
  }

  @Test
  fun windowExpiryWithSocketUpEndsOnlyTheCall() {
    joinRoom()
    connectCall()
    host.media.ice(IceState.FAILED)
    client.media.ice(IceState.FAILED)
    clock.advanceBy(30_000)
    assertEquals(Phase.JOINED, host.phase)
    assertEquals(Phase.JOINED, client.phase)
    assertTrue(host.output.kinds().contains("call-failed"))
    assertCallReleased(host)
    assertCallReleased(client)
  }

  @Test
  fun callEndedLocallyWhileDisconnectedIsEndedOnResume() {
    joinRoom()
    connectCall()
    net.drop(currentLink(), hostNoticesAfterMs = 6_000, clientNoticesAfterMs = 0)
    client.endpoint.reachable = false
    clock.runUntilIdle()
    assertTrue(client.call<Unit> { endCall(it) }.resolved) // no socket: the host learns it on resume
    assertEquals(Phase.RECONNECTING, client.phase)
    assertCallReleased(client)
    client.endpoint.reachable = true
    clock.advanceBy(8_000)
    assertEquals(Phase.JOINED, client.phase)
    assertEquals(Phase.JOINED, host.phase)
    assertCallReleased(host)
    assertTrue(client.sentTypes().contains("call-end"))
  }

  @Test
  fun ringingDoesNotSurviveADrop() {
    joinRoom()
    ring()
    net.drop(currentLink(), hostNoticesAfterMs = 0, clientNoticesAfterMs = 0)
    clock.runUntilIdle()
    assertTrue(client.output.kinds().contains("call-failed"))
    assertCallReleased(client)
    clock.advanceBy(1_000)
    assertEquals(Phase.JOINED, client.phase)
    assertEquals(Phase.JOINED, host.phase)
  }

  @Test
  fun leaveDoesNotReconnect() {
    joinRoom()
    connectCall()
    assertTrue(client.call<Unit> { disconnectFromHost(it) }.resolved)
    assertEquals(Phase.IDLE, client.phase)
    assertEquals(Phase.HOSTING, host.phase)
    assertEquals(listOf("call-end", "leave"), client.sentTypes().takeLast(2))
    assertEquals("peer-left", host.output.kinds().last())
    assertCallReleased(host)
    assertCallReleased(client)
    val attempts = client.endpoint.connectAttemptTimes.size
    clock.advanceBy(60_000)
    assertEquals(attempts, client.endpoint.connectAttemptTimes.size)
    assertFalse(host.output.states.any { it.phase == Phase.RECONNECTING })
    assertFalse(client.output.states.any { it.phase == Phase.RECONNECTING })
  }

  @Test
  fun serverStopDoesNotReconnect() {
    joinRoom()
    connectCall()
    assertTrue(host.call<Unit> { stopLocalServer(it) }.resolved)
    assertEquals(Phase.IDLE, host.phase)
    assertEquals(Phase.IDLE, client.phase)
    assertEquals("server-stopped", client.output.kinds().last())
    assertFalse(host.discovery.advertising)
    assertCallReleased(host)
    assertCallReleased(client)
    val attempts = client.endpoint.connectAttemptTimes.size
    clock.advanceBy(60_000)
    assertEquals(attempts, client.endpoint.connectAttemptTimes.size)
    assertFalse(client.output.states.any { it.phase == Phase.RECONNECTING })
  }

  @Test
  fun networkLossEntersReconnectingAndRecovers() {
    joinRoom()
    clock.post { client.controller.onNetworkChanged(NetworkState.NONE) }
    clock.runUntilIdle()
    assertEquals(Phase.RECONNECTING, client.phase)
    assertFalse(client.state.networkAvailable)
    clock.advanceBy(10_000)
    assertEquals(Phase.RECONNECTING, client.phase) // nothing to dial without a network
    clock.post { client.controller.onNetworkChanged(NetworkState(true, "192.168.1.20")) }
    clock.runUntilIdle()
    clock.advanceBy(1_000)
    assertEquals(Phase.JOINED, client.phase)
    assertEquals(Phase.JOINED, host.phase)
  }

  @Test
  fun hostReadvertisesWhenItsAddressChanges() {
    startHosting()
    clock.post { host.controller.onNetworkChanged(NetworkState(true, "10.0.0.5")) }
    clock.post { host.controller.onNetworkChanged(NetworkState(true, "10.0.0.6")) }
    clock.advanceBy(1_500)
    assertEquals(2, host.discovery.advertised.size) // debounced into one re-advertisement
    assertEquals("10.0.0.6", host.state.localAddress)
  }

  @Test
  fun shutdownReleasesEverything() {
    joinRoom()
    connectCall()
    assertTrue(host.call<Unit> { shutdown(it) }.resolved)
    assertEquals(Phase.IDLE, host.phase)
    assertCallReleased(host)
    assertFalse(host.discovery.advertising)
    assertEquals(null, host.endpoint.serverPort)
    clock.runUntilIdle()
    assertEquals(Phase.IDLE, client.phase)
    assertEquals("server-stopped", client.output.kinds().last())
    assertTrue(client.call<Unit> { shutdown(it) }.resolved)
  }

  @Test
  fun discoveryReportsHostsAndHonoursPhase() {
    assertTrue(client.call<Unit> { startDiscovery(it) }.resolved)
    assertTrue(client.discovery.browsing)
    clock.post { client.controller.onHostFound(DiscoveredHost("Alice", "192.168.1.10", 47800, "ABCDEF")) }
    clock.post { client.controller.onHostLost("Alice") }
    clock.runUntilIdle()
    assertEquals("ABCDEF", client.output.hostsFound.single().roomId)
    assertEquals(listOf("Alice"), client.output.hostsLost)
    assertTrue(client.call<Unit> { stopDiscovery(it) }.resolved)
    assertFalse(client.discovery.browsing)
    client.discovery.browseFailure = "NSD discovery failed"
    assertEquals("E_NSD", client.call<Unit> { startDiscovery(it) }.code)
    client.device.localNetworkDenied = true
    assertEquals("E_PERMISSION", client.call<Unit> { startDiscovery(it) }.code)
  }

  @Test
  fun everySnapshotIsCompleteAndOnlyEmittedOnChange() {
    joinRoom()
    connectCall()
    val states = client.output.states
    assertEquals(states.size, states.zipWithNext().count { (a, b) -> a != b } + 1)
    assertNotEquals(0, states.size)
  }

  @Test
  fun roomsAreFreshPerHostingSession() {
    val first = startHosting().roomId
    host.call<Unit> { stopLocalServer(it) }
    val second = startHosting().roomId
    assertNotEquals(first, second)
  }
}
