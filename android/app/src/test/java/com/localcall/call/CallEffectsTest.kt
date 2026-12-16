package com.localcall.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The effects the controller derives from its state (CallController.syncEffects): ring sounds,
 * the session foreground service and its notification, the incoming-call notification, the
 * window policy (keep-screen-on, lock screen, picture-in-picture) and the audio route. Same
 * in-memory world as CallControllerTest: two controllers, a virtual clock, fakes for Android.
 */
class CallEffectsTest {
  private lateinit var clock: VirtualScheduler
  private lateinit var net: FakeNetwork
  private lateinit var host: Phone
  private lateinit var client: Phone
  private var roomId = ""

  @Before
  fun setUp() {
    clock = VirtualScheduler()
    net = FakeNetwork(clock)
    host = Phone("host", "192.168.1.10", net, clock)
    client = Phone("client", "192.168.1.20", net, clock)
  }

  // ---- Helpers -----------------------------------------------------------------------------

  private fun startHosting() {
    val reply = host.call<ServerInfo> { startLocalServer("Alice", it) }
    assertTrue(reply.toString(), reply.resolved)
    roomId = reply.value!!.roomId
  }

  private fun joinRoom() {
    startHosting()
    assertTrue(client.call<Unit> { connectToHost(host.address, 47800, roomId, "Bob", it) }.resolved)
    assertEquals(Phase.JOINED, host.phase)
  }

  private fun ring() {
    assertTrue(client.call<Unit> { startVideoCall(it) }.resolved)
    assertEquals(Phase.INCOMING, host.phase)
  }

  private fun accept() {
    assertTrue(host.call<Unit> { acceptCall(it) }.resolved)
  }

  private fun connectCall() {
    ring()
    accept()
    host.media.ice(IceState.CONNECTED)
    client.media.ice(IceState.CONNECTED)
    clock.runUntilIdle()
    assertEquals(Phase.IN_CALL, host.phase)
  }

  private fun currentLink(): FakeNetwork.Link = host.endpoint.linkWith(client.endpoint)!!

  private fun background(phone: Phone) = phone.deliver { onAppForeground(false) }

  private fun foreground(phone: Phone) = phone.deliver { onAppForeground(true) }

  private fun routes(phone: Phone, vararg present: AudioRoute) =
    phone.deliver { onAudioRoutesChanged(present.toSet()) }

  /** Every way a ring can end, each on a fresh pair of phones that are ringing. */
  private val ringEndings: List<Pair<String, () -> Unit>> =
    listOf(
      "host accepts" to { accept() },
      "host rejects" to { assertTrue(host.call<Unit> { rejectCall(it) }.resolved) },
      "caller cancels" to { assertTrue(client.call<Unit> { endCall(it) }.resolved) },
      "nobody answers in 45 s" to { clock.advanceBy(45_000) },
      "the connection drops" to {
        net.drop(currentLink(), hostNoticesAfterMs = 0, clientNoticesAfterMs = 0)
        clock.runUntilIdle()
      },
      "the network goes away" to {
        host.deliver { onNetworkChanged(NetworkState.NONE) }
        client.deliver { onNetworkChanged(NetworkState.NONE) }
      },
      "host stops hosting" to { assertTrue(host.call<Unit> { stopLocalServer(it) }.resolved) },
      "caller leaves the room" to { assertTrue(client.call<Unit> { disconnectFromHost(it) }.resolved) },
      "both shut down" to {
        assertTrue(host.call<Unit> { shutdown(it) }.resolved)
        assertTrue(client.call<Unit> { shutdown(it) }.resolved)
      },
      "the caller's media engine fails" to {
        client.media.event { onMediaFailure(it, "native library missing") }
        clock.runUntilIdle()
      },
    )

  private fun forEachRingEnding(prepare: () -> Unit = {}, check: (String) -> Unit) {
    for ((name, end) in ringEndings) {
      setUp()
      joinRoom()
      prepare()
      ring()
      end()
      clock.runUntilIdle()
      check(name)
    }
  }

  // ---- Ringer ------------------------------------------------------------------------------

  @Test
  fun hostRingsAndCallerHearsRingback() {
    joinRoom()
    assertNull(host.ringer.playing)
    ring()
    assertEquals(RingKind.INCOMING, host.ringer.playing)
    assertEquals(RingKind.RINGBACK, client.ringer.playing)
    assertEquals(listOf("start INCOMING"), host.ringer.log)
    assertEquals(listOf("start RINGBACK"), client.ringer.log)
  }

  @Test
  fun everyEndOfTheRingSilencesBothPhones() {
    forEachRingEnding { name ->
      assertNull("$name: host still rings", host.ringer.playing)
      assertNull("$name: caller still hears ringback", client.ringer.playing)
      assertEquals("$name: host ringer", "stop", host.ringer.log.last())
      assertEquals("$name: caller ringer", "stop", client.ringer.log.last())
    }
  }

  @Test
  fun ringtoneStopsBeforeTheCallAudioStarts() {
    joinRoom()
    host.ringer.probe = { " callAudio=${host.device.audioActive}" }
    ring()
    accept()
    assertEquals(listOf("start INCOMING callAudio=false", "stop callAudio=false"), host.ringer.log)
    assertTrue(host.device.audioActive)
  }

  @Test
  fun callerHearsNoRingbackWhileAnotherAppHoldsTheAudio() {
    joinRoom()
    client.device.focusGranted = false
    ring()
    assertNull(client.ringer.playing)
    assertEquals(RingKind.INCOMING, host.ringer.playing)
    // Focus comes back while still ringing: ringback starts.
    client.deliver { onAudioFocusChanged(AudioFocusChange.GAIN) }
    assertEquals(RingKind.RINGBACK, client.ringer.playing)
  }

  @Test
  fun aSecondRingRingsAgain() {
    joinRoom()
    ring()
    assertTrue(host.call<Unit> { rejectCall(it) }.resolved)
    ring()
    assertEquals(listOf("start INCOMING", "stop", "start INCOMING"), host.ringer.log)
  }

  // ---- Session service ---------------------------------------------------------------------

  @Test
  fun sessionServiceFollowsTheRoomAndTheCall() {
    assertNull(host.device.session)
    startHosting()
    assertEquals(ServiceSpec("Hosting room $roomId", false, ServiceAction.STOP_HOSTING), host.device.session)
    assertTrue(host.device.sessionRunning)

    assertTrue(client.call<Unit> { connectToHost(host.address, 47800, roomId, "Bob", it) }.resolved)
    assertEquals(ServiceSpec("Connected to Bob", false, ServiceAction.STOP_HOSTING), host.device.session)
    assertEquals(ServiceSpec("Connected to Alice", false, ServiceAction.LEAVE_ROOM), client.device.session)

    ring()
    assertEquals(ServiceSpec("Incoming call from Bob", false, null), host.device.session)
    // The caller captures camera and microphone while ringing (own preview).
    assertEquals(ServiceSpec("Calling…", true, ServiceAction.END_CALL), client.device.session)

    accept()
    assertEquals(ServiceSpec("Connecting the call…", true, ServiceAction.END_CALL), host.device.session)
    host.media.ice(IceState.CONNECTED)
    client.media.ice(IceState.CONNECTED)
    clock.runUntilIdle()
    assertEquals("In call with Bob", host.device.session!!.text)
    assertEquals("In call with Alice", client.device.session!!.text)

    net.drop(currentLink(), hostNoticesAfterMs = 0, clientNoticesAfterMs = null)
    clock.runUntilIdle()
    assertEquals(Phase.RECONNECTING, host.phase)
    assertEquals(ServiceSpec("Reconnecting…", true, ServiceAction.END_CALL), host.device.session)
    assertTrue(host.device.serviceRunning)

    assertTrue(host.call<Unit> { endCall(it) }.resolved)
    assertEquals(ServiceSpec("Reconnecting…", false, ServiceAction.STOP_HOSTING), host.device.session)
    assertFalse(host.device.serviceRunning) // camera/microphone types dropped
    assertTrue(host.device.sessionRunning) // the room is still being restored

    assertTrue(host.call<Unit> { stopLocalServer(it) }.resolved)
    assertFalse(host.device.sessionRunning)
    assertEquals("stop", host.device.sessionLog.last())
  }

  @Test
  fun leavingStopsTheServiceAndTheHostGoesBackToHostingText() {
    joinRoom()
    connectCall()
    assertTrue(client.call<Unit> { disconnectFromHost(it) }.resolved)
    assertNull(client.device.session)
    assertFalse(client.device.sessionRunning)
    clock.runUntilIdle()
    assertEquals(Phase.HOSTING, host.phase)
    assertEquals(ServiceSpec("Hosting room $roomId", false, ServiceAction.STOP_HOSTING), host.device.session)
    assertFalse(host.device.serviceRunning)
  }

  @Test
  fun noServiceWhileOnlyConnecting() {
    startHosting()
    client.endpoint.reachable = false
    assertEquals("E_CONNECT", client.call<Unit> { connectToHost(host.address, 47800, roomId, "Bob", it) }.code)
    assertTrue(client.device.sessionLog.isEmpty())
  }

  @Test
  fun aRefusedSessionServiceIsReportedAndRetriedOnForeground() {
    host.device.serviceFailure = "ForegroundServiceStartNotAllowedException"
    startHosting()
    assertEquals(Phase.HOSTING, host.phase) // hosting works without it
    assertEquals("error", host.output.kinds().last())
    assertFalse(host.device.sessionRunning)
    // Not retried on every change, only when the app is in front again.
    joinRoomAsClientOnly()
    assertEquals(1, host.device.sessionLog.size)
    host.device.serviceFailure = null
    foreground(host)
    assertTrue(host.device.sessionRunning)
    assertEquals("Connected to Bob", host.device.session!!.text)
  }

  private fun joinRoomAsClientOnly() {
    assertTrue(client.call<Unit> { connectToHost(host.address, 47800, roomId, "Bob", it) }.resolved)
  }

  @Test
  fun refusedCameraTypesKeepTheSessionRunningAndUpdated() {
    joinRoom()
    ring()
    background(host)
    host.device.serviceFailure = "SecurityException: camera from background"
    host.call<Unit> { acceptCall(it) } // e.g. accepted without the activity in front
    assertEquals(Phase.NEGOTIATING, host.phase)
    assertEquals("error", host.output.kinds().last())
    assertTrue(host.device.sessionRunning)
    assertFalse(host.device.serviceRunning)
    assertEquals("Connecting the call…", host.device.session!!.text) // text still updated
    host.device.serviceFailure = null
    foreground(host)
    assertTrue(host.device.serviceRunning)
  }

  // ---- Incoming-call notification ----------------------------------------------------------

  @Test
  fun noIncomingNotificationWhileTheAppIsInFront() {
    joinRoom()
    ring()
    assertNull(host.ui.incoming)
    assertTrue(host.ui.incomingLog.isEmpty())
    assertEquals(RingKind.INCOMING, host.ringer.playing) // the ringtone plays anyway
  }

  @Test
  fun incomingNotificationFollowsTheForegroundState() {
    joinRoom()
    background(host)
    ring()
    assertEquals("Bob", host.ui.incoming)
    foreground(host)
    assertNull(host.ui.incoming)
    background(host)
    assertEquals("Bob", host.ui.incoming)
    assertEquals(listOf("show Bob", "clear", "show Bob"), host.ui.incomingLog)
    assertNull(client.ui.incoming) // never on the caller
  }

  @Test
  fun everyEndOfTheRingRemovesTheIncomingNotification() {
    forEachRingEnding(prepare = { background(host) }) { name ->
      assertEquals("$name: shown", "show Bob", host.ui.incomingLog.first())
      assertNull("$name: still shown", host.ui.incoming)
      assertEquals("$name", "clear", host.ui.incomingLog.last())
    }
  }

  @Test
  fun acceptFromTheNotificationAnswersOnceTheAppIsInFront() {
    joinRoom()
    background(host)
    ring()
    // MainActivity: onResume (the module reports foreground), then the pending Accept.
    foreground(host)
    host.deliver { answerFromNotification() }
    assertEquals(Phase.NEGOTIATING, host.phase)
    assertNull(host.ui.incoming)
    assertTrue(host.device.serviceRunning)
    // A stale Accept (the ring is over) does nothing.
    host.deliver { answerFromNotification() }
    assertEquals(Phase.NEGOTIATING, host.phase)
    assertFalse(host.output.kinds().contains("error"))
  }

  @Test
  fun acceptFromTheNotificationWithoutPermissionsLeavesTheRingForTheApp() {
    joinRoom()
    background(host)
    ring()
    host.device.callPermissions = false
    foreground(host)
    host.deliver { answerFromNotification() }
    assertEquals(Phase.INCOMING, host.phase)
    assertEquals("error", host.output.kinds().last())
    assertEquals(RingKind.INCOMING, host.ringer.playing)
  }

  // ---- Window policy: keep-screen-on, lock screen, picture-in-picture ----------------------

  @Test
  fun keepScreenOnAndLockScreenFollowThePhase() {
    fun policy(phone: Phone) = phone.ui.policy
    assertEquals(WindowPolicy.NONE, policy(host))
    startHosting()
    assertFalse(policy(host).keepScreenOn)
    joinRoomAsClientOnly()
    assertFalse(policy(host).keepScreenOn)
    assertFalse(policy(client).keepScreenOn)

    ring()
    assertTrue(policy(client).keepScreenOn) // outgoing
    assertTrue(policy(client).showWhenLocked)
    assertFalse(policy(client).turnScreenOn)
    assertTrue(policy(host).keepScreenOn) // incoming
    assertTrue(policy(host).showWhenLocked)
    assertTrue(policy(host).turnScreenOn)

    accept()
    assertTrue(policy(host).keepScreenOn) // negotiating
    assertFalse(policy(host).turnScreenOn)
    host.media.ice(IceState.CONNECTED)
    client.media.ice(IceState.CONNECTED)
    clock.runUntilIdle()
    assertTrue(policy(host).keepScreenOn) // inCall
    assertTrue(policy(client).keepScreenOn)

    net.drop(currentLink(), hostNoticesAfterMs = 0, clientNoticesAfterMs = null)
    clock.runUntilIdle()
    assertEquals(Phase.RECONNECTING, host.phase)
    assertTrue(policy(host).keepScreenOn) // call reconnect
    assertTrue(host.call<Unit> { endCall(it) }.resolved)
    assertEquals(Phase.RECONNECTING, host.phase)
    assertFalse(policy(host).keepScreenOn) // reconnecting without a call
    assertFalse(policy(host).showWhenLocked)
  }

  @Test
  fun everyEndOfACallClearsKeepScreenOn() {
    val endings: List<Pair<String, () -> Unit>> =
      listOf(
        "host ends" to { host.call<Unit> { endCall(it) } },
        "client ends" to { client.call<Unit> { endCall(it) } },
        "host stops hosting" to { host.call<Unit> { stopLocalServer(it) } },
        "client leaves" to { client.call<Unit> { disconnectFromHost(it) } },
        "reconnect window expires" to {
          net.drop(currentLink(), hostNoticesAfterMs = 0, clientNoticesAfterMs = 0)
          client.endpoint.reachable = false
          clock.advanceBy(31_000)
        },
        "media fails" to { host.media.event { onMediaFailure(it, "boom") } },
        "shutdown" to {
          host.call<Unit> { shutdown(it) }
          client.call<Unit> { shutdown(it) }
        },
      )
    for ((name, end) in endings) {
      setUp()
      joinRoom()
      connectCall()
      assertTrue(host.ui.policy.keepScreenOn)
      end()
      clock.runUntilIdle()
      for (phone in listOf(host, client)) {
        assertFalse("$name: ${phone.name} keeps the screen on", phone.ui.policy.keepScreenOn)
        assertFalse("$name: ${phone.name} shows over the lock screen", phone.ui.policy.showWhenLocked)
        assertFalse("$name: ${phone.name} PiP armed", phone.ui.policy.pictureInPicture)
      }
    }
  }

  @Test
  fun pictureInPictureIsArmedOnlyDuringACall() {
    joinRoom()
    assertFalse(host.ui.policy.pictureInPicture)
    ring()
    assertFalse(host.ui.policy.pictureInPicture) // incoming
    assertFalse(client.ui.policy.pictureInPicture) // outgoing
    accept()
    assertTrue(host.ui.policy.pictureInPicture) // negotiating
    assertTrue(client.ui.policy.pictureInPicture)
    assertTrue(client.call<Boolean> { toggleMicrophone(it) }.resolved)
    assertFalse(client.ui.policy.micEnabled) // the PiP action shows "Unmute"
    client.call<Unit> { endCall(it) }
    clock.runUntilIdle()
    assertFalse(client.ui.policy.pictureInPicture)
    assertFalse(host.ui.policy.pictureInPicture)
  }

  @Test
  fun enterPictureInPictureOnlyDuringACall() {
    fun enter(phone: Phone) = phone.call<Unit> { enterPictureInPicture(it) }
    assertEquals("E_STATE", enter(host).code) // idle
    startHosting()
    assertEquals("E_STATE", enter(host).code) // hosting
    joinRoomAsClientOnly()
    assertEquals("E_STATE", enter(client).code) // joined
    ring()
    assertEquals("E_STATE", enter(client).code) // outgoing
    assertEquals("E_STATE", enter(host).code) // incoming
    assertEquals(0, host.ui.pipRequests + client.ui.pipRequests)
    accept()
    assertTrue(enter(host).resolved) // negotiating
    host.media.ice(IceState.CONNECTED)
    client.media.ice(IceState.CONNECTED)
    clock.runUntilIdle()
    assertTrue(enter(client).resolved) // inCall

    client.ui.pipFailure = "Activity must be resumed to enter picture-in-picture"
    assertEquals("E_STATE", enter(client).code)
    client.ui.pipSupported = false
    assertEquals("E_STATE", enter(client).code)

    net.drop(currentLink(), hostNoticesAfterMs = 0, clientNoticesAfterMs = null)
    clock.runUntilIdle()
    assertEquals(Phase.RECONNECTING, host.phase)
    assertTrue(enter(host).resolved) // call reconnect
  }

  @Test
  fun pictureInPictureModeIsReportedInTheSnapshot() {
    joinRoom()
    connectCall()
    host.deliver { onPictureInPictureChanged(true) }
    assertTrue(host.state.pictureInPicture)
    assertTrue(host.output.states.last().pictureInPicture)
    host.deliver { onPictureInPictureChanged(false) }
    assertFalse(host.state.pictureInPicture)
  }

  // ---- Audio route -------------------------------------------------------------------------

  @Test
  fun videoCallStartsOnTheLoudspeakerWithoutHeadsets() {
    joinRoom()
    assertEquals(AudioRoute.SPEAKER, client.state.audioRoute)
    assertEquals(listOf(AudioRoute.SPEAKER, AudioRoute.EARPIECE), client.state.availableAudioRoutes)
    assertTrue(client.state.speakerOn)
    assertNull(client.device.route) // nothing is touched outside a call
    ring()
    assertEquals(AudioRoute.SPEAKER, client.device.route)
  }

  @Test
  fun defaultPrefersBluetoothThenWired() {
    joinRoom()
    routes(client, AudioRoute.SPEAKER, AudioRoute.EARPIECE, AudioRoute.WIRED)
    assertEquals(AudioRoute.WIRED, client.state.audioRoute)
    // The earpiece is not offered while a wired headset is plugged in.
    assertEquals(listOf(AudioRoute.SPEAKER, AudioRoute.WIRED), client.state.availableAudioRoutes)
    assertFalse(client.state.speakerOn)
    routes(client, AudioRoute.SPEAKER, AudioRoute.EARPIECE, AudioRoute.WIRED, AudioRoute.BLUETOOTH)
    assertEquals(AudioRoute.BLUETOOTH, client.state.audioRoute)
    ring()
    assertEquals(AudioRoute.BLUETOOTH, client.device.route)
  }

  @Test
  fun setAudioRouteAppliesAndSyncsSpeakerOn() {
    joinRoom()
    connectCall()
    assertTrue(client.call<Unit> { setAudioRoute("earpiece", it) }.resolved)
    assertEquals(AudioRoute.EARPIECE, client.device.route)
    assertEquals(AudioRoute.EARPIECE, client.state.audioRoute)
    assertFalse(client.state.speakerOn)
    assertTrue(client.call<Unit> { setAudioRoute("speaker", it) }.resolved)
    assertTrue(client.state.speakerOn)
    assertEquals(AudioRoute.SPEAKER, client.device.route)
    // Not available, or not a route at all.
    assertEquals("E_STATE", client.call<Unit> { setAudioRoute("bluetooth", it) }.code)
    assertEquals("E_STATE", client.call<Unit> { setAudioRoute("hdmi", it) }.code)
    assertEquals(AudioRoute.SPEAKER, client.state.audioRoute)
  }

  @Test
  fun setSpeakerOnPicksAHeadsetOrTheEarpiece() {
    joinRoom()
    connectCall()
    assertTrue(client.call<Unit> { setSpeakerOn(false, it) }.resolved)
    assertEquals(AudioRoute.EARPIECE, client.device.route)
    routes(client, AudioRoute.SPEAKER, AudioRoute.EARPIECE, AudioRoute.BLUETOOTH)
    assertEquals(AudioRoute.EARPIECE, client.state.audioRoute) // an explicit choice holds
    assertTrue(client.call<Unit> { setSpeakerOn(true, it) }.resolved)
    assertEquals(AudioRoute.SPEAKER, client.device.route)
    assertTrue(client.call<Unit> { setSpeakerOn(false, it) }.resolved)
    assertEquals(AudioRoute.BLUETOOTH, client.device.route)
    assertFalse(client.state.speakerOn)
  }

  @Test
  fun automaticRouteFollowsHeadsetsAnExplicitChoiceDoesNot() {
    joinRoom()
    connectCall()
    routes(client, AudioRoute.SPEAKER, AudioRoute.EARPIECE, AudioRoute.WIRED)
    assertEquals(AudioRoute.WIRED, client.device.route) // automatic: the headset takes over
    routes(client, AudioRoute.SPEAKER, AudioRoute.EARPIECE)
    assertEquals(AudioRoute.SPEAKER, client.device.route)
    assertTrue(client.call<Unit> { setAudioRoute("speaker", it) }.resolved)
    routes(client, AudioRoute.SPEAKER, AudioRoute.EARPIECE, AudioRoute.WIRED)
    assertEquals(AudioRoute.SPEAKER, client.device.route) // the user's pick holds
  }

  @Test
  fun removedRouteFallsBackBluetoothWiredSpeaker() {
    joinRoom()
    connectCall()
    routes(client, AudioRoute.SPEAKER, AudioRoute.EARPIECE, AudioRoute.WIRED, AudioRoute.BLUETOOTH)
    assertTrue(client.call<Unit> { setAudioRoute("bluetooth", it) }.resolved)
    routes(client, AudioRoute.SPEAKER, AudioRoute.EARPIECE, AudioRoute.WIRED) // headset off
    assertEquals(AudioRoute.WIRED, client.device.route)
    routes(client, AudioRoute.SPEAKER, AudioRoute.EARPIECE) // unplugged
    assertEquals(AudioRoute.SPEAKER, client.device.route) // not the earpiece: a video call
    assertTrue(client.state.speakerOn)

    // An earpiece pick disappears when a wired headset is plugged in, and does not come back.
    assertTrue(client.call<Unit> { setAudioRoute("earpiece", it) }.resolved)
    routes(client, AudioRoute.SPEAKER, AudioRoute.EARPIECE, AudioRoute.WIRED)
    assertEquals(AudioRoute.WIRED, client.device.route)
    routes(client, AudioRoute.SPEAKER, AudioRoute.EARPIECE)
    assertEquals(AudioRoute.SPEAKER, client.device.route)
    assertEquals(
      listOf(
        AudioRoute.SPEAKER, // call start, no headsets
        AudioRoute.BLUETOOTH, // automatic: headsets appeared
        AudioRoute.WIRED,
        AudioRoute.SPEAKER,
        AudioRoute.EARPIECE,
        AudioRoute.WIRED,
        AudioRoute.SPEAKER,
      ),
      client.device.routeLog,
    )
  }

  @Test
  fun routeChoiceCarriesIntoTheNextCall() {
    joinRoom()
    assertTrue(client.call<Unit> { setAudioRoute("earpiece", it) }.resolved) // before any call
    assertEquals(AudioRoute.EARPIECE, client.state.audioRoute)
    assertNull(client.device.route)
    connectCall()
    assertEquals(AudioRoute.EARPIECE, client.device.routeLog.first())
    client.call<Unit> { endCall(it) }
    clock.runUntilIdle()
    assertFalse(client.state.speakerOn)
    ring()
    assertEquals(AudioRoute.EARPIECE, client.device.route)
  }
}
