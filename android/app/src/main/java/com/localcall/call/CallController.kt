package com.localcall.call

import com.localcall.localpeer.truncateUtf8
import java.io.IOException
import java.security.SecureRandom
import kotlin.random.Random
import kotlin.random.asKotlinRandom

/**
 * The call state machine: rooms, ringing, the WebRTC negotiation and reconnection, on top of
 * signaling protocol v2 (docs/signaling-protocol.md).
 *
 * Threading: confined to one thread (the [CallScheduler]). Module calls are posted to it, and
 * every port delivers its callbacks on it, so nothing here is locked. Async continuations
 * (connect results, SDP callbacks, timers) re-check the state they were started for and do
 * nothing if it changed: a [Call] or [Reconnect] object they captured that is no longer current,
 * a connection id that is not [connectionId], or a changed [hostEpoch]. This replaces the old
 * TypeScript engine's epoch counter.
 *
 * Phases (see NativeCoveCall.ts):
 * ```
 * host:   idle -> hosting -> joined -> incoming -> negotiating -> inCall -> joined ...
 *                               \-> reconnecting (socket or ICE lost) -> joined | inCall | hosting
 * client: idle -> connecting -> joined -> outgoing -> negotiating -> inCall -> joined ...
 *                               \-> reconnecting -> joined | inCall | idle
 * ```
 * A call ("call exists") spans outgoing (client) / accept (host) until it ends. While it exists
 * the camera, microphone, audio mode/focus and the camera/microphone types of the foreground
 * service are held; ending it releases all of them and returns both sides to `joined`. Only
 * leave / stopLocalServer / disconnectFromHost / shutdown, or an expired reconnect window, end
 * the room.
 *
 * Side effects that follow the state (ring sounds, the session service and its notification, the
 * incoming-call notification, keep-screen-on, lock screen and picture-in-picture, the audio
 * route) are not started and stopped along each code path. [publish] runs after every command
 * and event and [syncEffects] derives each of them from the current state, calling a port only
 * when the derived value changes. Every way out of a state therefore also ends its effects.
 */
internal class CallController(
  private val scheduler: CallScheduler,
  private val signaling: SignalingPort,
  private val discovery: DiscoveryPort,
  private val media: MediaEngine,
  private val device: DeviceServices,
  private val output: CallOutput,
  private val ringer: Ringer,
  private val ui: CallUi,
  private val timings: CallTimings = CallTimings(),
  private val random: Random = SecureRandom().asKotlinRandom(),
  private val log: (String) -> Unit = {},
) : MediaEngine.Listener {

  // ---- Published state ---------------------------------------------------------------------

  private var role = Role.NONE
  private var phase = Phase.IDLE
  private var roomId = ""
  private var serviceName = ""
  private var port = 0
  private var peerName = ""
  private var peerAddress = ""
  // Optimistic until the first report from the network monitor.
  private var network = NetworkState(available = true, address = "")
  private var micEnabled = true
  private var cameraEnabled = true
  private var facing = Facing.FRONT
  private var hasLocalVideo = false
  private var hasRemoteVideo = false
  private var remoteMicEnabled = true
  private var remoteCameraEnabled = true
  private var audioInterrupted = false
  private var callStartedAtMs = 0L
  private var inPictureInPicture = false
  private var lastPublished: CallSnapshot? = null

  // ---- Audio route -------------------------------------------------------------------------

  /** Output kinds the device has right now (raw; [AudioRoutes.available] applies the rules). */
  private var presentRoutes: Set<AudioRoute> = setOf(AudioRoute.SPEAKER)
  /** The user's pick; null = automatic. Kept across calls until that device goes away. */
  private var routeChoice: AudioRoute? = null
  /** The route handed to the device while call audio is on; null outside a call. */
  private var appliedRoute: AudioRoute? = null

  // ---- Effects derived in syncEffects() ----------------------------------------------------

  private var ringing: RingKind? = null
  private var windowPolicy = WindowPolicy.NONE
  private var incomingShownFor: String? = null

  /** The session service: running (with [serviceMedia] types), being changed, or stopped. */
  private var serviceRunning = false
  private var serviceMedia = false
  private var serviceShown: ServiceSpec? = null
  /** Token of the start/change in flight; answers of older requests are ignored. */
  private var servicePending: Int? = null
  private var serviceRequests = 0
  /** The last start or type change was refused (e.g. from the background): retried on foreground. */
  private var serviceRefused = false

  // ---- Room --------------------------------------------------------------------------------

  private class Target(val address: String, val port: Int)

  private class PendingJoin(val reply: Reply<Unit>) {
    var timer: Cancellable? = null
  }

  private class Reconnect(val window: Cancellable) {
    var retry: Cancellable? = null
    var attempt = 0
    /** Client: a TCP connect is in flight. */
    var connecting = false
    /** Client: join{resume} sent on the current socket, joined not received yet. */
    var resuming = false
    /** Client: the host answered busy (it has not noticed our old socket died yet). */
    var busy = false
    /** The room socket itself dropped during this episode (not only ICE). */
    var linkLost = false

    fun cancel() {
      window.cancel()
      retry?.cancel()
    }
  }

  private var displayName = ""
  /** Bumped whenever a host session starts or ends; NSD callbacks of an old session are ignored. */
  private var hostEpoch = 0
  /** The signaling connection we consider live. Events of any other connection are stale. */
  private var connectionId: Int? = null
  private var connectionAddress = ""
  /** join/joined exchanged on [connectionId]. */
  private var handshakeDone = false
  private var joinTimer: Cancellable? = null
  /** Host: session of the client holding the room's slot (kept during its reconnect window). Client: ours. */
  private var sessionId: String? = null
  private var pendingJoin: PendingJoin? = null
  private var lastTarget: Target? = null
  private var readvertiseTimer: Cancellable? = null
  private var reconnect: Reconnect? = null

  private var userDiscovery = false
  private var reconnectDiscovery = false
  private val knownHosts = LinkedHashMap<String, DiscoveredHost>()

  // ---- Call --------------------------------------------------------------------------------

  private class Ring(val startedAtMs: Long, val timer: Cancellable)

  private enum class RemoteDescription {
    NONE,
    APPLYING,
    APPLIED,
  }

  private class Call(val id: Int) {
    /** Past ringing: negotiating, inCall, or reconnecting with this call. */
    var accepted = false
    var peerOpen = false
    var remoteDescription = RemoteDescription.NONE
    /** Remote candidates that arrived before their description was applied. */
    val pendingRemoteCandidates = ArrayList<IceCandidateInfo>()
    /** Local candidates are held while an SDP is being created until that SDP has been sent. */
    var holdLocalCandidates = false
    val heldLocalCandidates = ArrayList<IceCandidateInfo>()
    var sdpInFlight = false
    /** Host: an offer is out and unanswered. */
    var awaitingAnswer = false
    /** Client: an offer that arrived while the previous one was still being applied. */
    var queuedOffer: SignalMessage.Offer? = null
    var iceState = IceState.NEW
    var iceDisconnectTimer: Cancellable? = null
    var negotiationTimer: Cancellable? = null
    var cameraLost = false
    var cameraRetry: Cancellable? = null
    var switchingCamera = false

    val iceGood: Boolean
      get() = iceState == IceState.CONNECTED || iceState == IceState.COMPLETED
  }

  private var ring: Ring? = null
  private var call: Call? = null
  private var nextCallId = 0
  private var focusLostPermanently = false
  private var appInForeground = true

  // ---- Snapshot ----------------------------------------------------------------------------

  fun snapshot(): CallSnapshot {
    val routes = AudioRoutes.available(presentRoutes)
    val route = AudioRoutes.effective(routes, routeChoice)
    return CallSnapshot(
      role = role,
      phase = phase,
      roomId = roomId,
      serviceName = serviceName,
      localAddress = network.address,
      port = port,
      peerName = peerName,
      peerAddress = peerAddress,
      micEnabled = micEnabled,
      cameraEnabled = cameraEnabled,
      speakerOn = route == AudioRoute.SPEAKER,
      facing = facing,
      hasLocalVideo = hasLocalVideo,
      hasRemoteVideo = hasRemoteVideo,
      remoteCameraEnabled = remoteCameraEnabled,
      remoteMicEnabled = remoteMicEnabled,
      audioInterrupted = audioInterrupted,
      networkAvailable = network.available,
      callActive = call?.accepted == true,
      callStartedAtMs = callStartedAtMs,
      audioRoute = route,
      availableAudioRoutes = routes,
      pictureInPicture = inPictureInPicture,
    )
  }

  /** Emits the snapshot if anything changed and syncs the effects; runs after every command and event. */
  private fun publish() {
    val snapshot = snapshot()
    if (snapshot != lastPublished) {
      lastPublished = snapshot
      output.onState(snapshot)
    }
    syncEffects()
  }

  fun getState(reply: Reply<CallSnapshot>) = reply.resolve(snapshot())

  // ---- Host commands -----------------------------------------------------------------------

  fun startLocalServer(name: String, reply: Reply<ServerInfo>) {
    command(reply) {
      if (role != Role.NONE || phase != Phase.IDLE) {
        return reply.reject(ErrorCodes.STATE, "Cannot host while ${phase.wire}")
      }
      if (device.isLocalNetworkPermissionDenied()) {
        return reply.reject(ErrorCodes.PERMISSION, LOCAL_NETWORK_DENIED)
      }
      val boundPort =
        try {
          signaling.startServer()
        } catch (e: IOException) {
          return reply.reject(ErrorCodes.IO, "Could not open the signaling server: ${e.message}")
        } catch (e: SecurityException) {
          return reply.reject(ErrorCodes.PERMISSION, "Could not open the signaling server: ${e.message}")
        }
      val epoch = ++hostEpoch
      role = Role.HOST
      phase = Phase.HOSTING
      displayName = cleanName(name)
      serviceName = displayName
      roomId = RoomIds.generate(random)
      port = boundPort
      network = device.network()
      log("hosting room $roomId on port $port as '$serviceName'")
      publish() // address and port are useful before NSD answers
      discovery.advertise(serviceName, port, advertisedAttributes()) { result ->
        event {
          if (epoch != hostEpoch) {
            reply.reject(ErrorCodes.STATE, "Hosting was stopped before it finished starting")
            return@event
          }
          result
            .onSuccess { serviceName = it }
            .onFailure {
              log("NSD registration failed: ${it.message}")
              notice(
                NoticeKind.ERROR,
                "Nearby discovery is unavailable (${it.message}). The other phone can still join " +
                  "with the address ${network.address.ifEmpty { "of this phone" }}, port $port " +
                  "and room $roomId.",
              )
            }
          reply.resolve(ServerInfo(roomId, serviceName, network.address, port))
        }
      }
    }
  }

  fun stopLocalServer(reply: Reply<Unit>) {
    command(reply) {
      if (role == Role.HOST) closeHostRoom()
      reply.resolve(Unit)
    }
  }

  fun acceptCall(reply: Reply<Unit>) {
    command(reply) {
      if (role != Role.HOST || phase != Phase.INCOMING) {
        return reply.reject(ErrorCodes.STATE, "No incoming call to accept")
      }
      if (!device.hasCallPermissions()) {
        return reply.reject(ErrorCodes.PERMISSION, MEDIA_PERMISSIONS_MISSING)
      }
      ring?.timer?.cancel()
      ring = null
      val c = beginCall() // silences the ringtone before the audio mode changes
      send(SignalMessage.CallAccept)
      acceptedCall(c)
      media.openPeer(c.id)
      c.peerOpen = true
      sendOffer(c, restart = false)
      reply.resolve(Unit)
    }
  }

  fun rejectCall(reply: Reply<Unit>) {
    command(reply) {
      if (role != Role.HOST || phase != Phase.INCOMING) {
        return reply.reject(ErrorCodes.STATE, "No incoming call to reject")
      }
      send(SignalMessage.CallReject)
      ring?.timer?.cancel()
      ring = null
      resetCallPreferences()
      phase = Phase.JOINED
      reply.resolve(Unit)
    }
  }

  // ---- Client commands ---------------------------------------------------------------------

  fun startDiscovery(reply: Reply<Unit>) {
    command(reply) {
      val allowed =
        (role == Role.NONE && phase == Phase.IDLE) || (role == Role.CLIENT && phase == Phase.RECONNECTING)
      if (!allowed) return reply.reject(ErrorCodes.STATE, "Discovery is not available while ${phase.wire}")
      if (device.isLocalNetworkPermissionDenied()) {
        return reply.reject(ErrorCodes.PERMISSION, LOCAL_NETWORK_DENIED)
      }
      userDiscovery = true
      knownHosts.clear()
      discovery.startBrowsing { failure ->
        event {
          if (failure == null) {
            reply.resolve(Unit)
          } else {
            userDiscovery = false
            reply.reject(ErrorCodes.NSD, failure.message ?: "Discovery could not start")
          }
        }
      }
    }
  }

  fun stopDiscovery(reply: Reply<Unit>) {
    command(reply) {
      userDiscovery = false
      if (!reconnectDiscovery) discovery.stopBrowsing()
      reply.resolve(Unit)
    }
  }

  fun connectToHost(ip: String, port: Int, roomId: String, name: String, reply: Reply<Unit>) {
    command(reply) {
      if (role != Role.NONE || phase != Phase.IDLE) {
        return reply.reject(ErrorCodes.STATE, "Cannot connect while ${phase.wire}")
      }
      val address = ip.trim()
      if (address.isEmpty()) return reply.reject(ErrorCodes.CONNECT, "Enter the host's address")
      if (port !in 1..65535) return reply.reject(ErrorCodes.CONNECT, "Invalid port $port")
      val room = RoomIds.normalize(roomId)
      if (room.isEmpty()) return reply.reject(ErrorCodes.ROOM, "Enter the room id shown on the host")
      if (device.isLocalNetworkPermissionDenied()) {
        return reply.reject(ErrorCodes.PERMISSION, LOCAL_NETWORK_DENIED)
      }
      role = Role.CLIENT
      phase = Phase.CONNECTING
      this.roomId = room
      this.port = port
      displayName = cleanName(name)
      peerAddress = address
      serviceName = knownHosts.values.firstOrNull { it.address == address && it.port == port }?.serviceName.orEmpty()
      sessionId = RoomIds.newSessionId(random)
      lastTarget = Target(address, port)
      val attempt = PendingJoin(reply)
      pendingJoin = attempt
      log("connecting to $address:$port, room $room")
      signaling.connect(address, port) { outcome -> event { onJoinConnectResult(attempt, outcome) } }
    }
  }

  /** Leaves the room on purpose, ending any call first; also aborts a connect in flight. */
  fun disconnectFromHost(reply: Reply<Unit>) {
    command(reply) {
      if (role == Role.CLIENT) leaveClientRoom()
      reply.resolve(Unit)
    }
  }

  fun startVideoCall(reply: Reply<Unit>) {
    command(reply) {
      if (role != Role.CLIENT || phase != Phase.JOINED || !roomLinkUp()) {
        return reply.reject(ErrorCodes.STATE, "Join a room before calling")
      }
      if (!device.hasCallPermissions()) {
        return reply.reject(ErrorCodes.PERMISSION, MEDIA_PERMISSIONS_MISSING)
      }
      beginCall()
      send(SignalMessage.CallRequest)
      sendMediaState()
      phase = Phase.OUTGOING
      ring = Ring(scheduler.monotonicMs(), schedule(timings.ringTimeoutMs) { onOutgoingRingTimeout() })
      reply.resolve(Unit)
    }
  }

  // ---- Call controls -----------------------------------------------------------------------

  fun endCall(reply: Reply<Unit>) {
    command(reply) {
      val c = call ?: return reply.reject(ErrorCodes.STATE, "There is no call to end")
      when {
        phase == Phase.OUTGOING -> {
          send(SignalMessage.CallCancel)
          endCallLocally(NoticeKind.CALL_ENDED_LOCAL, "Call cancelled")
        }
        c.accepted -> {
          // While reconnecting the socket may be down; the peer then learns it on resume.
          send(SignalMessage.CallEnd)
          endCallLocally(NoticeKind.CALL_ENDED_LOCAL, "Call ended")
        }
        else -> return reply.reject(ErrorCodes.STATE, "There is no call to end")
      }
      reply.resolve(Unit)
    }
  }

  fun toggleMicrophone(reply: Reply<Boolean>) {
    command(reply) {
      if (!canControlMedia()) return reply.reject(ErrorCodes.STATE, "No call")
      micEnabled = !micEnabled
      call?.let { media.setMicEnabled(it.id, micEnabled) }
      sendMediaState()
      reply.resolve(micEnabled)
    }
  }

  fun toggleCamera(reply: Reply<Boolean>) {
    command(reply) {
      if (!canControlMedia()) return reply.reject(ErrorCodes.STATE, "No call")
      cameraEnabled = !cameraEnabled
      call?.let {
        it.cameraRetry?.cancel()
        it.cameraLost = false
        media.setCameraEnabled(it.id, cameraEnabled, facing)
      }
      if (!cameraEnabled) hasLocalVideo = false
      sendMediaState()
      reply.resolve(cameraEnabled)
    }
  }

  fun switchCamera(reply: Reply<String>) {
    command(reply) {
      if (!canControlMedia()) return reply.reject(ErrorCodes.STATE, "No call")
      val c = call
      if (c == null || !cameraEnabled || c.cameraLost) {
        // No running camera: the choice applies when it starts.
        facing = facing.flipped()
        return reply.resolve(facing.wire)
      }
      if (c.switchingCamera) return reply.reject(ErrorCodes.STATE, "A camera switch is already in progress")
      c.switchingCamera = true
      media.switchCamera(c.id, facing.flipped()) { result ->
        event {
          c.switchingCamera = false
          if (call !== c) return@event reply.reject(ErrorCodes.STATE, "The call ended")
          result
            .onSuccess {
              facing = it
              reply.resolve(it.wire)
            }
            .onFailure {
              val code = if (it is NoSuchElementException) ErrorCodes.STATE else ErrorCodes.MEDIA
              reply.reject(code, it.message ?: "Camera switch failed")
            }
        }
      }
    }
  }

  /** true: the loudspeaker; false: a headset if connected, else the earpiece. Kept like a route choice. */
  fun setSpeakerOn(enabled: Boolean, reply: Reply<Unit>) {
    command(reply) {
      val routes = AudioRoutes.available(presentRoutes)
      routeChoice = if (enabled) AudioRoute.SPEAKER else AudioRoutes.personal(routes)
      reply.resolve(Unit) // publish() applies it
    }
  }

  fun setAudioRoute(route: String, reply: Reply<Unit>) {
    command(reply) {
      val wanted = AudioRoute.fromWire(route)
      if (wanted == null || wanted !in AudioRoutes.available(presentRoutes)) {
        return reply.reject(ErrorCodes.STATE, "The audio route '$route' is not available")
      }
      routeChoice = wanted
      reply.resolve(Unit)
    }
  }

  fun enterPictureInPicture(reply: Reply<Unit>) {
    command(reply) {
      if (!pictureInPictureAllowed()) {
        return reply.reject(ErrorCodes.STATE, "Picture-in-picture is only available during a call")
      }
      if (!ui.isPictureInPictureSupported()) {
        return reply.reject(ErrorCodes.STATE, "This device does not support picture-in-picture")
      }
      ui.enterPictureInPicture { error ->
        event {
          if (error == null) reply.resolve(Unit)
          else reply.reject(ErrorCodes.STATE, error.message ?: "Picture-in-picture was refused")
        }
      }
    }
  }

  /** The Accept action of the incoming-call notification, once the activity is in front. */
  fun answerFromNotification() {
    event {
      if (role != Role.HOST || phase != Phase.INCOMING) {
        log("stale Accept from the notification ignored (${phase.wire})")
        return@event
      }
      acceptCall(
        object : Reply<Unit> {
          override fun resolve(value: Unit) = Unit

          // The in-app incoming screen is up: it asks for the permissions and accepts from there.
          override fun reject(code: String, message: String) = notice(NoticeKind.ERROR, message)
        }
      )
    }
  }

  // ---- Common ------------------------------------------------------------------------------

  fun shutdown(reply: Reply<Unit>) {
    command(reply) {
      shutdownNow()
      reply.resolve(Unit)
    }
  }

  /** Releases everything, whatever the role or phase. Idempotent. */
  fun shutdownNow() {
    when (role) {
      Role.HOST -> closeHostRoom()
      Role.CLIENT -> leaveClientRoom()
      Role.NONE -> Unit
    }
    // Defensive: nothing should be left, but a half-finished start must not survive a shutdown.
    call?.let { releaseCall(it) }
    call = null
    userDiscovery = false
    reconnectDiscovery = false
    discovery.stopBrowsing()
    knownHosts.clear()
    publish()
  }

  // ---- Platform events ---------------------------------------------------------------------

  fun onNetworkChanged(state: NetworkState) {
    event {
      val previous = network
      network = state
      if (!state.available) {
        knownHosts.clear() // addresses are stale after a network loss
        if (phase in LINKED_PHASES || phase == Phase.RECONNECTING) {
          // The room socket is as good as dead. Close it now instead of waiting for the heartbeat
          // timeout, so the resume starts cleanly once the network is back.
          if (connectionId != null) {
            closeConnection()
            call?.awaitingAnswer = false
          }
          reconnect?.let {
            it.linkLost = true
            it.resuming = false
            it.busy = false
          }
        }
        if (phase in LINKED_PHASES) enterReconnecting("the network was lost")
        return@event
      }
      if (role == Role.HOST && (!previous.available || previous.address != state.address)) {
        scheduleReadvertise()
      }
      val r = reconnect ?: return@event
      if (role == Role.CLIENT) {
        startReconnectDiscovery() // restarts browsing on the new network
        r.attempt = 0
      }
      scheduleTick(0)
    }
  }

  fun onAudioFocusChanged(change: AudioFocusChange) {
    event {
      val c = call ?: return@event
      when (change) {
        AudioFocusChange.LOSS_TRANSIENT,
        AudioFocusChange.LOSS -> {
          focusLostPermanently = change == AudioFocusChange.LOSS
          if (!audioInterrupted) interruptAudio(c)
        }
        AudioFocusChange.GAIN -> if (audioInterrupted) resumeAudio(c)
      }
    }
  }

  fun onAppForeground(foreground: Boolean) {
    event {
      appInForeground = foreground
      if (!foreground) return@event
      // Send the snapshot again even if unchanged: a defensive re-sync of the UI whenever the app
      // comes back (a recreated activity, the notification's Accept).
      lastPublished = null
      // A refused service start (or camera/microphone types, which need the foreground) is
      // tried again by publish() now.
      serviceRefused = false
      val c = call ?: return@event
      if (c.cameraLost && cameraEnabled) recoverCamera(c)
      if (audioInterrupted && focusLostPermanently && device.requestAudioFocusAgain()) resumeAudio(c)
    }
  }

  /** The output devices changed (also reported once at start-up). */
  fun onAudioRoutesChanged(present: Set<AudioRoute>) {
    event {
      presentRoutes = present
      val choice = routeChoice
      if (choice != null && choice !in AudioRoutes.available(present)) {
        // The choice holds until its device goes away; then the automatic order applies again.
        log("audio route ${choice.wire} went away")
        routeChoice = null
      }
    }
  }

  fun onPictureInPictureChanged(active: Boolean) {
    event { inPictureInPicture = active }
  }

  fun onHostFound(host: DiscoveredHost) {
    event {
      knownHosts[host.serviceName] = host
      output.onHostFound(host)
      val r = reconnect ?: return@event
      if (role == Role.CLIENT && connectionId == null && !r.connecting && matchesRoom(host)) {
        log("rediscovered '${host.serviceName}' at ${host.address}:${host.port}")
        r.attempt = 0
        scheduleTick(0)
      }
    }
  }

  fun onHostLost(serviceName: String) {
    event {
      knownHosts.remove(serviceName)
      output.onHostLost(serviceName)
    }
  }

  // ---- Signaling events --------------------------------------------------------------------

  fun onSignalingConnected(id: Int, remoteAddress: String) {
    event {
      val wanted =
        when (role) {
          Role.HOST -> phase != Phase.IDLE
          Role.CLIENT -> pendingJoin != null || reconnect?.connecting == true
          Role.NONE -> false
        }
      if (!wanted) {
        signaling.close(id)
        return@event
      }
      connectionId = id
      connectionAddress = remoteAddress
      handshakeDone = false
      if (role == Role.HOST) {
        // A peer that never says join must not hold the single slot.
        joinTimer?.cancel()
        joinTimer = schedule(timings.joinTimeoutMs) {
          if (connectionId == id && !handshakeDone) {
            log("dropping a connection that never joined")
            closeConnection()
          }
        }
      }
    }
  }

  fun onSignalingMessage(id: Int, line: String) {
    event {
      if (id != connectionId) return@event
      val message = SignalCodec.decode(line)
      if (message == null) {
        log("<- ignored unknown or malformed line (${line.length} bytes)")
        return@event
      }
      log("<- ${describe(message)}")
      if (role == Role.HOST) onHostMessage(message) else onClientMessage(message)
    }
  }

  fun onSignalingDisconnected(id: Int, reason: String, message: String) {
    event {
      if (id != connectionId) return@event // our own close, or an already replaced connection
      log("connection closed ($reason): $message")
      connectionId = null
      handshakeDone = false
      joinTimer?.cancel()
      call?.awaitingAnswer = false
      if (pendingJoin != null) {
        failJoin(ErrorCodes.CONNECT, "The host closed the connection: $message")
        return@event
      }
      when (phase) {
        in LINKED_PHASES -> enterReconnecting("the connection dropped ($reason)")
        Phase.RECONNECTING -> {
          val r = reconnect ?: return@event
          r.linkLost = true
          r.resuming = false
          if (role == Role.CLIENT) {
            val delay = if (r.busy) timings.busyRetryMs else 0
            r.busy = false
            scheduleTick(delay)
          }
        }
        else -> Unit // hosting: a socket that never joined went away
      }
    }
  }

  // ---- Media events ------------------------------------------------------------------------

  override fun onLocalCandidate(callId: Int, candidate: IceCandidateInfo) {
    event {
      val c = currentCall(callId) ?: return@event
      if (c.holdLocalCandidates || !roomLinkUp()) {
        c.heldLocalCandidates += candidate
      } else {
        send(SignalMessage.Ice(candidate))
      }
    }
  }

  override fun onIceState(callId: Int, state: IceState) {
    event {
      val c = currentCall(callId) ?: return@event
      c.iceState = state
      log("ICE $state")
      when (state) {
        IceState.CONNECTED,
        IceState.COMPLETED -> {
          c.iceDisconnectTimer?.cancel()
          c.iceDisconnectTimer = null
          if (phase == Phase.NEGOTIATING && roomLinkUp()) {
            c.negotiationTimer?.cancel()
            phase = Phase.IN_CALL
            device.refreshCallAudio()
            if (callStartedAtMs == 0L) callStartedAtMs = scheduler.wallClockMs()
          } else if (phase == Phase.RECONNECTING) {
            maybeRestored()
          }
        }
        IceState.DISCONNECTED ->
          if (c.iceDisconnectTimer == null) {
            c.iceDisconnectTimer = schedule(timings.iceDisconnectGraceMs) {
              c.iceDisconnectTimer = null
              if (call === c && c.iceState == IceState.DISCONNECTED) onMediaPathFailed(c)
            }
          }
        IceState.FAILED -> {
          c.iceDisconnectTimer?.cancel()
          c.iceDisconnectTimer = null
          onMediaPathFailed(c)
        }
        else -> Unit
      }
    }
  }

  override fun onLocalVideo(callId: Int, capturing: Boolean) {
    event {
      val c = currentCall(callId) ?: return@event
      hasLocalVideo = capturing && cameraEnabled
      if (capturing) c.cameraLost = false
    }
  }

  override fun onRemoteVideo(callId: Int, available: Boolean) {
    event { if (currentCall(callId) != null) hasRemoteVideo = available }
  }

  override fun onCameraFailure(callId: Int, message: String) {
    event {
      val c = currentCall(callId) ?: return@event
      log("camera failure: $message")
      hasLocalVideo = false
      if (!cameraEnabled || c.cameraLost) return@event
      c.cameraLost = true
      // In the background the system may take the camera away; recover on the next foreground.
      // In the foreground (e.g. another app grabbed it briefly) retry once after a pause.
      if (appInForeground) {
        c.cameraRetry?.cancel()
        c.cameraRetry = schedule(timings.cameraRetryMs) {
          if (call === c && c.cameraLost && cameraEnabled && appInForeground) recoverCamera(c)
        }
      }
    }
  }

  override fun onMediaFailure(callId: Int, message: String) {
    event {
      val c = currentCall(callId) ?: return@event
      log("media engine failure: $message")
      when {
        phase == Phase.OUTGOING -> send(SignalMessage.CallCancel)
        c.accepted -> send(SignalMessage.CallEnd)
      }
      endCallLocally(NoticeKind.CALL_FAILED, message)
    }
  }

  // ---- Host message handling ---------------------------------------------------------------

  private fun onHostMessage(message: SignalMessage) {
    if (message is SignalMessage.Join) return onJoin(message)
    if (!handshakeDone) return // nothing but join is valid before joining
    val c = call
    when (message) {
      SignalMessage.CallRequest -> {
        maybeRestored()
        if (phase != Phase.JOINED) return
        phase = Phase.INCOMING
        ring = Ring(scheduler.monotonicMs(), schedule(timings.ringTimeoutMs) { onIncomingRingTimeout() })
      }
      SignalMessage.CallCancel ->
        when {
          phase == Phase.INCOMING -> {
            val ringing = ring
            ring = null
            ringing?.timer?.cancel()
            val age = ringing?.let { scheduler.monotonicMs() - it.startedAtMs } ?: 0
            // The client cancels by itself after 45 s; that is "unanswered", not "cancelled".
            val unanswered = age >= timings.ringTimeoutMs - timings.unansweredToleranceMs
            resetCallPreferences()
            phase = Phase.JOINED
            if (unanswered) notice(NoticeKind.CALL_UNANSWERED, "Missed call from ${peerName.ifEmpty { "your peer" }}")
            else notice(NoticeKind.CALL_CANCELLED, "${peerName.ifEmpty { "The caller" }} hung up")
          }
          // The cancel crossed our accept.
          c != null -> endCallLocally(NoticeKind.CALL_CANCELLED, "The caller hung up")
        }
      is SignalMessage.Answer -> {
        if (c == null || !c.awaitingAnswer) return
        c.awaitingAnswer = false
        c.remoteDescription = RemoteDescription.APPLYING
        media.acceptAnswer(c.id, message.sdp) { result ->
          event {
            if (call !== c) return@event
            result
              .onSuccess {
                c.remoteDescription = RemoteDescription.APPLIED
                flushRemoteCandidates(c)
              }
              .onFailure {
                log("applying the answer failed: ${it.message}")
                c.remoteDescription = RemoteDescription.NONE
                onMediaPathFailed(c)
              }
          }
        }
      }
      is SignalMessage.Ice -> c?.let { onRemoteCandidate(it, message.candidate) }
      SignalMessage.RestartRequest -> if (c != null && c.accepted && !c.awaitingAnswer) sendOffer(c, restart = true)
      is SignalMessage.Media -> onRemoteMedia(message)
      SignalMessage.CallEnd ->
        when {
          c != null -> endCallLocally(NoticeKind.CALL_ENDED_REMOTE, "${peerName.ifEmpty { "Your peer" }} ended the call")
          phase == Phase.INCOMING -> {
            ring?.timer?.cancel()
            ring = null
            resetCallPreferences()
            phase = Phase.JOINED
            notice(NoticeKind.CALL_CANCELLED, "The caller hung up")
          }
        }
      SignalMessage.Leave -> {
        val who = peerName.ifEmpty { "Your peer" }
        if (call != null) endCallLocally(NoticeKind.CALL_ENDED_REMOTE, "$who left the room")
        releaseMember()
        notice(NoticeKind.PEER_LEFT, "$who left the room")
      }
      else -> log("ignored ${describe(message)} (not for the host)")
    }
  }

  private fun onJoin(message: SignalMessage.Join) {
    if (handshakeDone) return // a second join on the same socket
    joinTimer?.cancel()
    val reserved = sessionId
    when {
      message.v != PROTOCOL_VERSION -> rejectJoin(RejectReason.VERSION)
      RoomIds.normalize(message.roomId) != roomId -> rejectJoin(RejectReason.ROOM)
      reserved != null && message.sessionId == reserved -> resumeMember(message)
      // The slot belongs to a client that dropped and may still come back.
      reserved != null -> rejectJoin(RejectReason.BUSY)
      else -> admitMember(message)
    }
  }

  private fun rejectJoin(reason: RejectReason) {
    log("rejecting join: ${reason.wire}")
    send(SignalMessage.JoinRejected(reason))
    closeConnection()
  }

  private fun admitMember(message: SignalMessage.Join) {
    sessionId = message.sessionId
    handshakeDone = true
    peerName = cleanPeerName(message.name)
    peerAddress = connectionAddress
    send(SignalMessage.Joined(PROTOCOL_VERSION, serviceName, roomId, callActive = false))
    phase = Phase.JOINED
    remoteMicEnabled = true
    remoteCameraEnabled = true
    notice(NoticeKind.PEER_JOINED, "${peerName.ifEmpty { "A guest" }} joined the room")
  }

  private fun resumeMember(message: SignalMessage.Join) {
    handshakeDone = true
    peerAddress = connectionAddress
    if (message.name.isNotBlank()) peerName = cleanPeerName(message.name)
    val c = call?.takeIf { it.accepted }
    send(SignalMessage.Joined(PROTOCOL_VERSION, serviceName, roomId, callActive = c != null))
    if (c != null) {
      // Media resumes on the same peer connection: ICE restart. A client that no longer has
      // the call answers call-end instead and we end it then.
      sendMediaState()
      c.awaitingAnswer = false
      sendOffer(c, restart = true)
      if (reconnect != null) scheduleTick(timings.iceRestartRetryMs)
    }
    maybeRestored()
  }

  /** The member left or its reconnect window ran out: the room is free again. */
  private fun releaseMember() {
    cancelReconnect()
    closeConnection()
    ring?.timer?.cancel()
    ring = null
    sessionId = null
    peerName = ""
    peerAddress = ""
    remoteMicEnabled = true
    remoteCameraEnabled = true
    phase = Phase.HOSTING
  }

  private fun onIncomingRingTimeout() {
    if (phase != Phase.INCOMING) return
    ring = null
    resetCallPreferences()
    phase = Phase.JOINED
    notice(NoticeKind.CALL_UNANSWERED, "Missed call from ${peerName.ifEmpty { "your peer" }}")
  }

  private fun closeHostRoom() {
    hostEpoch++
    if (roomLinkUp()) {
      if (call?.accepted == true) send(SignalMessage.CallEnd)
      send(SignalMessage.Leave)
    }
    if (call != null) endCallLocally(NoticeKind.CALL_ENDED_LOCAL, "Call ended")
    ring?.timer?.cancel()
    ring = null
    cancelReconnect()
    closeConnection()
    signaling.stopServer()
    discovery.stopAdvertising()
    resetRoom()
  }

  // ---- Client message handling -------------------------------------------------------------

  private fun onJoinConnectResult(attempt: PendingJoin, outcome: ConnectOutcome) {
    if (pendingJoin !== attempt) return // cancelled meanwhile; the close covered the socket
    when (outcome) {
      ConnectOutcome.Connected -> {
        if (connectionId == null) return failJoin(ErrorCodes.CONNECT, "The connection closed at once")
        send(SignalMessage.Join(PROTOCOL_VERSION, roomId, displayName, sessionId.orEmpty(), resume = false))
        attempt.timer = schedule(timings.joinTimeoutMs) {
          if (pendingJoin === attempt) failJoin(ErrorCodes.CONNECT, "The host did not answer")
        }
      }
      ConnectOutcome.AlreadyConnected -> failJoin(ErrorCodes.CONNECT, "A connection is already open")
      is ConnectOutcome.Failed ->
        failJoin(
          if (device.isLocalNetworkPermissionDenied()) ErrorCodes.PERMISSION else ErrorCodes.CONNECT,
          outcome.message,
        )
    }
  }

  private fun failJoin(code: String, message: String) {
    val attempt = pendingJoin ?: return
    pendingJoin = null
    attempt.timer?.cancel()
    log("join failed: $code $message")
    closeConnection()
    resetRoom()
    attempt.reply.reject(code, message)
  }

  private fun onClientMessage(message: SignalMessage) {
    val c = call
    when (message) {
      is SignalMessage.Joined ->
        when {
          pendingJoin != null -> completeJoin(message)
          reconnect?.resuming == true -> onResumed(message)
        }
      is SignalMessage.JoinRejected -> onJoinRefused(message.reason)
      SignalMessage.Busy -> onJoinRefused(RejectReason.BUSY)
      else -> {
        if (!handshakeDone) return
        when (message) {
          SignalMessage.CallAccept -> {
            if (phase != Phase.OUTGOING || c == null) return
            ring?.timer?.cancel()
            ring = null
            acceptedCall(c)
          }
          SignalMessage.CallReject -> {
            if (phase != Phase.OUTGOING) return
            endCallLocally(NoticeKind.CALL_REJECTED, "${peerName.ifEmpty { "The host" }} declined the call")
          }
          is SignalMessage.Offer -> {
            if (c == null || !c.accepted) {
              // We have no call (e.g. we cancelled as the host accepted): tell the host.
              if (c == null) send(SignalMessage.CallEnd)
              return
            }
            if (!c.peerOpen) {
              media.openPeer(c.id)
              c.peerOpen = true
            }
            if (c.sdpInFlight) c.queuedOffer = message else applyOffer(c, message)
          }
          is SignalMessage.Ice -> c?.let { onRemoteCandidate(it, message.candidate) }
          is SignalMessage.Media -> onRemoteMedia(message)
          SignalMessage.CallEnd ->
            if (c != null) {
              endCallLocally(NoticeKind.CALL_ENDED_REMOTE, "${peerName.ifEmpty { "Your peer" }} ended the call")
            }
          SignalMessage.Leave -> {
            if (call != null) endCallLocally(NoticeKind.CALL_ENDED_REMOTE, "The host closed the room")
            val name = peerName.ifEmpty { "The host" }
            closeClientRoom()
            notice(NoticeKind.SERVER_STOPPED, "$name stopped hosting")
          }
          else -> log("ignored ${describe(message)} (not for the client)")
        }
      }
    }
  }

  private fun completeJoin(message: SignalMessage.Joined) {
    val attempt = pendingJoin ?: return
    if (message.v != PROTOCOL_VERSION) {
      return failJoin(ErrorCodes.VERSION, "The host speaks protocol v${message.v}, this app v$PROTOCOL_VERSION")
    }
    pendingJoin = null
    attempt.timer?.cancel()
    handshakeDone = true
    peerName = cleanPeerName(message.name)
    if (serviceName.isEmpty()) serviceName = peerName
    phase = Phase.JOINED
    log("joined room $roomId hosted by '$peerName'")
    attempt.reply.resolve(Unit)
  }

  private fun onJoinRefused(reason: RejectReason) {
    if (pendingJoin != null) {
      val (code, text) =
        when (reason) {
          RejectReason.ROOM -> ErrorCodes.ROOM to "Wrong room id"
          RejectReason.VERSION -> ErrorCodes.VERSION to "The host runs an incompatible version of the app"
          RejectReason.BUSY -> ErrorCodes.BUSY to "The host already has a guest"
        }
      return failJoin(code, text)
    }
    val r = reconnect ?: return
    if (!r.resuming && reason != RejectReason.BUSY) return
    if (reason == RejectReason.BUSY) {
      // The host has not noticed our old socket died; it frees the slot within its 6 s timeout.
      r.busy = true
    } else {
      // The room is gone (the host restarted with a new room id on the same address).
      abandonRoom("The host's room no longer exists")
    }
  }

  private fun onResumed(message: SignalMessage.Joined) {
    val r = reconnect ?: return
    r.resuming = false
    joinTimer?.cancel()
    if (message.v != PROTOCOL_VERSION || RoomIds.normalize(message.roomId) != roomId) {
      return abandonRoom("The host's room no longer exists")
    }
    handshakeDone = true
    r.attempt = 0
    if (message.name.isNotBlank()) peerName = cleanPeerName(message.name)
    log("resumed room $roomId (host callActive=${message.callActive})")
    val c = call
    when {
      c != null && message.callActive -> {
        // The host follows with offer{restart}; if it does not, the tick asks for one.
        sendMediaState()
        scheduleTick(timings.iceRestartRetryMs)
      }
      c != null -> endCallLocally(NoticeKind.CALL_ENDED_REMOTE, "The call ended while reconnecting")
      message.callActive -> send(SignalMessage.CallEnd) // the host still holds a call we no longer have
    }
    maybeRestored()
  }

  private fun onOutgoingRingTimeout() {
    if (phase != Phase.OUTGOING) return
    send(SignalMessage.CallCancel)
    endCallLocally(NoticeKind.CALL_UNANSWERED, "No answer")
  }

  private fun leaveClientRoom() {
    pendingJoin?.let { attempt ->
      pendingJoin = null
      attempt.timer?.cancel()
      // E_STATE, not E_CONNECT: the user cancelled, nothing failed (the UI shows no error for it).
      attempt.reply.reject(ErrorCodes.STATE, "Connection attempt cancelled")
    }
    if (roomLinkUp()) {
      when {
        phase == Phase.OUTGOING -> send(SignalMessage.CallCancel)
        call?.accepted == true -> send(SignalMessage.CallEnd)
      }
      send(SignalMessage.Leave)
    }
    if (call != null) endCallLocally(NoticeKind.CALL_ENDED_LOCAL, "Call ended")
    closeClientRoom()
  }

  private fun closeClientRoom() {
    cancelReconnect()
    closeConnection()
    resetRoom()
  }

  // ---- Calls -------------------------------------------------------------------------------

  /**
   * Acquires everything a call needs: camera + mic, audio mode/focus and route. The camera and
   * microphone types of the foreground service follow in [syncEffects].
   */
  private fun beginCall(): Call {
    // The host's ringtone must stop before the audio mode and focus change underneath it.
    syncRinger()
    val c = Call(++nextCallId)
    call = c
    audioInterrupted = false
    focusLostPermanently = false
    val route = AudioRoutes.effective(AudioRoutes.available(presentRoutes), routeChoice)
    appliedRoute = route
    val focusGranted = device.startCallAudio(route)
    if (!focusGranted) {
      // Another app (typically a phone call) holds focus: start muted, resume on focus gain.
      audioInterrupted = true
      focusLostPermanently = true
    }
    media.start(c.id, MediaSettings(micEnabled, cameraEnabled, facing, audioSuspended = audioInterrupted), this)
    if (!focusGranted) notice(NoticeKind.AUDIO_INTERRUPTED, "Another app is using the audio")
    return c
  }

  /** Both sides: the host accepted. Media negotiation starts. */
  private fun acceptedCall(c: Call) {
    c.accepted = true
    phase = Phase.NEGOTIATING
    sendMediaState()
    c.negotiationTimer = schedule(timings.negotiationTimeoutMs) {
      if (call === c && phase == Phase.NEGOTIATING) onMediaPathFailed(c)
    }
  }

  /**
   * Releases the call and, for any call or ring, emits [kind]. Phases inside a call return to
   * `joined`; `reconnecting` stays (the room is still being restored).
   */
  private fun endCallLocally(kind: NoticeKind?, message: String) {
    val c = call
    val hadRing = ring != null
    val durationMs = if (callStartedAtMs > 0) (scheduler.wallClockMs() - callStartedAtMs).coerceAtLeast(0) else 0
    ring?.timer?.cancel()
    ring = null
    if (c != null) releaseCall(c)
    call = null
    callStartedAtMs = 0
    hasLocalVideo = false
    hasRemoteVideo = false
    remoteMicEnabled = true
    remoteCameraEnabled = true
    audioInterrupted = false
    focusLostPermanently = false
    resetCallPreferences()
    if (phase == Phase.OUTGOING || phase == Phase.INCOMING || phase == Phase.NEGOTIATING || phase == Phase.IN_CALL) {
      phase = Phase.JOINED
    }
    if (kind != null && (c != null || hadRing)) notice(kind, message, durationMs)
    if (reconnect != null) maybeRestored()
  }

  private fun releaseCall(c: Call) {
    c.iceDisconnectTimer?.cancel()
    c.negotiationTimer?.cancel()
    c.cameraRetry?.cancel()
    media.stop(c.id)
    device.stopCallAudio()
    appliedRoute = null
    // The service drops its camera/microphone types in syncEffects() (call == null from here).
  }

  /** Mic/camera choices last for one call (and its reconnects); the next call starts with both on. */
  private fun resetCallPreferences() {
    micEnabled = true
    cameraEnabled = true
  }

  private fun canControlMedia() = call != null || phase == Phase.INCOMING

  private fun currentCall(callId: Int): Call? = call?.takeIf { it.id == callId }

  private fun recoverCamera(c: Call) {
    c.cameraRetry?.cancel()
    c.cameraLost = false
    log("restarting the camera")
    media.restartCamera(c.id)
  }

  private fun interruptAudio(c: Call) {
    audioInterrupted = true
    media.setAudioSuspended(c.id, true)
    sendMediaState()
    notice(NoticeKind.AUDIO_INTERRUPTED, "Another app is using the audio; your microphone is muted")
  }

  private fun resumeAudio(c: Call) {
    audioInterrupted = false
    focusLostPermanently = false
    media.setAudioSuspended(c.id, false)
    sendMediaState()
    notice(NoticeKind.AUDIO_RESUMED, "Audio is back")
  }

  private fun onRemoteMedia(message: SignalMessage.Media) {
    remoteMicEnabled = message.mic
    remoteCameraEnabled = message.camera
  }

  private fun sendMediaState() {
    if (roomLinkUp()) send(SignalMessage.Media(mic = micEnabled && !audioInterrupted, camera = cameraEnabled))
  }

  // ---- SDP and ICE -------------------------------------------------------------------------

  /** Host only (the host always offers, so there is no glare). */
  private fun sendOffer(c: Call, restart: Boolean) {
    if (c.sdpInFlight || !roomLinkUp() || !c.peerOpen) return
    c.sdpInFlight = true
    c.awaitingAnswer = true
    beginHoldingCandidates(c)
    media.createOffer(c.id, restart) { result ->
      event {
        if (call !== c) return@event
        c.sdpInFlight = false
        result
          .onSuccess { sdp ->
            if (send(SignalMessage.Offer(sdp, restart))) {
              releaseHeldCandidates(c)
            } else {
              c.awaitingAnswer = false // socket gone; the resume will offer again
            }
          }
          .onFailure {
            log("creating the offer failed: ${it.message}")
            c.awaitingAnswer = false
            c.holdLocalCandidates = false
            onMediaPathFailed(c)
          }
      }
    }
  }

  /** Client only. */
  private fun applyOffer(c: Call, offer: SignalMessage.Offer) {
    c.sdpInFlight = true
    c.remoteDescription = RemoteDescription.APPLYING
    beginHoldingCandidates(c)
    media.acceptOffer(c.id, offer.sdp) { result ->
      event {
        if (call !== c) return@event
        c.sdpInFlight = false
        result
          .onSuccess { answer ->
            c.remoteDescription = RemoteDescription.APPLIED
            flushRemoteCandidates(c)
            if (send(SignalMessage.Answer(answer))) releaseHeldCandidates(c)
          }
          .onFailure {
            log("applying the offer failed: ${it.message}")
            c.remoteDescription = RemoteDescription.NONE
            c.holdLocalCandidates = false
            onMediaPathFailed(c)
          }
        c.queuedOffer?.let {
          c.queuedOffer = null
          applyOffer(c, it)
        }
      }
    }
  }

  /** Candidates gathered from now on belong to the SDP being created; they wait until it is sent. */
  private fun beginHoldingCandidates(c: Call) {
    c.holdLocalCandidates = true
    // Unsent candidates of an earlier description are useless once a new one replaces it.
    c.heldLocalCandidates.clear()
  }

  private fun releaseHeldCandidates(c: Call) {
    c.holdLocalCandidates = false
    val held = c.heldLocalCandidates.toList()
    c.heldLocalCandidates.clear()
    held.forEach { send(SignalMessage.Ice(it)) }
  }

  private fun onRemoteCandidate(c: Call, candidate: IceCandidateInfo) {
    if (c.peerOpen && c.remoteDescription == RemoteDescription.APPLIED) {
      media.addRemoteCandidate(c.id, candidate)
    } else if (c.pendingRemoteCandidates.size < MAX_PENDING_CANDIDATES) {
      c.pendingRemoteCandidates += candidate
    }
  }

  private fun flushRemoteCandidates(c: Call) {
    val pending = c.pendingRemoteCandidates.toList()
    c.pendingRemoteCandidates.clear()
    pending.forEach { media.addRemoteCandidate(c.id, it) }
  }

  /** ICE failed / stayed disconnected / negotiation never finished. */
  private fun onMediaPathFailed(c: Call) {
    when (phase) {
      Phase.NEGOTIATING,
      Phase.IN_CALL -> enterReconnecting("media path lost (ICE ${c.iceState})")
      // A restart attempt itself failed: try again soon (not in a hot loop). While the socket is
      // down the redial schedule (backoff) is left alone.
      Phase.RECONNECTING -> if (roomLinkUp()) scheduleTick(MIN_RETRY_MS)
      else -> Unit
    }
  }

  // ---- Reconnection ------------------------------------------------------------------------

  private fun enterReconnecting(reason: String) {
    if (phase !in LINKED_PHASES) return
    log("reconnecting: $reason")
    // A ringing call does not survive a drop; an accepted one does.
    when (phase) {
      Phase.OUTGOING -> endCallLocally(NoticeKind.CALL_FAILED, "The connection dropped while calling")
      Phase.INCOMING -> {
        ring?.timer?.cancel()
        ring = null
        resetCallPreferences()
      }
      else -> Unit
    }
    call?.negotiationTimer?.cancel()
    phase = Phase.RECONNECTING
    reconnect =
      Reconnect(schedule(timings.reconnectWindowMs) { onReconnectWindowExpired() }).apply {
        linkLost = connectionId == null || !network.available
      }
    if (role == Role.CLIENT) startReconnectDiscovery()
    scheduleTick(0)
  }

  private fun scheduleTick(delayMs: Long) {
    val r = reconnect ?: return
    r.retry?.cancel()
    r.retry = schedule(delayMs) { if (reconnect === r) tick(r) }
  }

  private fun tick(r: Reconnect) {
    maybeRestored()
    if (reconnect !== r) return
    val c = call
    if (connectionId != null) {
      // The socket is up, so only ICE broke (or a resume is in flight).
      if (handshakeDone && c != null && c.accepted) {
        if (role == Role.HOST) {
          if (!c.awaitingAnswer) sendOffer(c, restart = true)
        } else {
          send(SignalMessage.RestartRequest)
        }
      }
      scheduleTick(timings.iceRestartRetryMs)
      return
    }
    if (role == Role.HOST) return // the host cannot dial; it waits for the client's join{resume}
    if (r.connecting || !network.available) return // the network/connect event kicks us again
    val target = reconnectTarget()
    val delay = timings.backoff(r.attempt)
    r.attempt++
    if (target == null) {
      scheduleTick(delay)
      return
    }
    r.connecting = true
    log("redialing ${target.address}:${target.port} (attempt ${r.attempt})")
    signaling.connect(target.address, target.port) { outcome ->
      event {
        r.connecting = false
        if (reconnect !== r) return@event
        when (outcome) {
          ConnectOutcome.Connected -> {
            if (connectionId == null) return@event scheduleTick(delay)
            r.resuming = true
            lastTarget = target
            peerAddress = target.address
            port = target.port
            send(SignalMessage.Join(PROTOCOL_VERSION, roomId, displayName, sessionId.orEmpty(), resume = true))
            joinTimer?.cancel()
            val resumed = connectionId
            joinTimer = schedule(timings.joinTimeoutMs) {
              if (connectionId == resumed && !handshakeDone) closeConnection()
              if (reconnect === r) scheduleTick(0)
            }
          }
          ConnectOutcome.AlreadyConnected -> {
            signaling.close(null)
            scheduleTick(delay)
          }
          is ConnectOutcome.Failed -> scheduleTick(delay)
        }
      }
    }
  }

  /** Prefer the host as freshly discovered (its address may have changed), else the last address. */
  private fun reconnectTarget(): Target? {
    val found = knownHosts.values.firstOrNull { matchesRoom(it) }
    return found?.let { Target(it.address, it.port) } ?: lastTarget
  }

  private fun matchesRoom(host: DiscoveredHost): Boolean =
    if (host.roomId.isNotEmpty()) RoomIds.normalize(host.roomId) == roomId
    else serviceName.isNotEmpty() && host.serviceName == serviceName

  /** reconnecting -> joined/inCall once the socket is joined again and, with a call, ICE is up. */
  private fun maybeRestored() {
    val r = reconnect ?: return
    if (!roomLinkUp()) return
    val c = call
    if (c != null && !c.iceGood) return
    reconnect = null
    r.cancel()
    stopReconnectDiscovery()
    phase = if (c != null) Phase.IN_CALL else Phase.JOINED
    if (c != null) device.refreshCallAudio()
    if (c != null && callStartedAtMs == 0L) callStartedAtMs = scheduler.wallClockMs()
    // An episode where only ICE broke and the call then ended restored nothing worth announcing.
    if (c != null || r.linkLost) {
      notice(NoticeKind.RECONNECTED, if (c != null) "Call reconnected" else "Reconnected")
    }
  }

  private fun onReconnectWindowExpired() {
    val r = reconnect ?: return
    if (roomLinkUp()) {
      // The room link is fine, only the call's media could not be restored: end the call,
      // keep the room (both sides return to joined).
      reconnect = null
      r.cancel()
      stopReconnectDiscovery()
      if (call != null) {
        send(SignalMessage.CallEnd)
        endCallLocally(NoticeKind.CALL_FAILED, "The media connection could not be restored")
      }
      phase = Phase.JOINED
      return
    }
    abandonRoom("Lost the connection to ${peerName.ifEmpty { "your peer" }}")
  }

  /** Reconnect failed for good: host back to hosting, client to idle, everything released. */
  private fun abandonRoom(message: String) {
    val durationMs = if (callStartedAtMs > 0) (scheduler.wallClockMs() - callStartedAtMs).coerceAtLeast(0) else 0
    if (call != null || ring != null) endCallLocally(null, "")
    if (role == Role.HOST) releaseMember() else closeClientRoom()
    notice(NoticeKind.CONNECTION_LOST, message, durationMs)
  }

  private fun cancelReconnect() {
    reconnect?.cancel()
    reconnect = null
    stopReconnectDiscovery()
  }

  private fun startReconnectDiscovery() {
    reconnectDiscovery = true
    discovery.startBrowsing { failure -> if (failure != null) log("rediscovery failed: ${failure.message}") }
  }

  private fun stopReconnectDiscovery() {
    if (!reconnectDiscovery) return
    reconnectDiscovery = false
    if (!userDiscovery) discovery.stopBrowsing()
  }

  private fun scheduleReadvertise() {
    readvertiseTimer?.cancel()
    val epoch = hostEpoch
    // Debounced: a reconnecting Wi-Fi often reports several changes in a row.
    readvertiseTimer = schedule(timings.readvertiseDelayMs) {
      if (epoch != hostEpoch || role != Role.HOST) return@schedule
      log("network changed while hosting; re-advertising '$serviceName'")
      discovery.advertise(serviceName, port, advertisedAttributes()) { result ->
        event {
          if (epoch != hostEpoch) return@event
          result.onSuccess { serviceName = it }.onFailure { log("re-advertising failed: ${it.message}") }
        }
      }
    }
  }

  // ---- Room plumbing -----------------------------------------------------------------------

  private fun roomLinkUp() = connectionId != null && handshakeDone

  private fun send(message: SignalMessage): Boolean {
    val id = connectionId ?: return false
    log("-> ${describe(message)}")
    signaling.send(id, SignalCodec.encode(message))
    return true
  }

  /** Graceful: lines already queued (leave, join-rejected) are still delivered. */
  private fun closeConnection() {
    val id = connectionId
    connectionId = null
    handshakeDone = false
    joinTimer?.cancel()
    signaling.close(id)
  }

  private fun resetRoom() {
    joinTimer?.cancel()
    readvertiseTimer?.cancel()
    cancelReconnect()
    connectionId = null
    handshakeDone = false
    sessionId = null
    pendingJoin = null
    lastTarget = null
    role = Role.NONE
    phase = Phase.IDLE
    roomId = ""
    serviceName = ""
    port = 0
    peerName = ""
    peerAddress = ""
    displayName = ""
    remoteMicEnabled = true
    remoteCameraEnabled = true
  }

  private fun advertisedAttributes() = mapOf("room" to roomId, "v" to PROTOCOL_VERSION.toString())

  private fun cleanName(name: String): String {
    val cleaned = name.replace(CONTROL_CHARS, " ").trim()
    return truncateUtf8(cleaned.ifEmpty { device.defaultDisplayName().ifEmpty { "Cove" } }, MAX_NAME_BYTES)
  }

  private fun cleanPeerName(name: String) = truncateUtf8(name.replace(CONTROL_CHARS, " ").trim(), MAX_NAME_BYTES)

  // ---- Effects derived from the state ------------------------------------------------------

  private fun syncEffects() {
    syncRinger()
    syncAudioRoute()
    syncWindow()
    syncIncomingNotification()
    syncService()
  }

  /** A call exists past ringing: negotiating, inCall, or reconnecting with an accepted call. */
  private fun pictureInPictureAllowed(): Boolean =
    phase == Phase.NEGOTIATING || phase == Phase.IN_CALL || (phase == Phase.RECONNECTING && call?.accepted == true)

  /** Host ringing: the ringtone. Caller waiting for an answer: ringback (not while audio is taken). */
  private fun syncRinger() {
    val wanted =
      when {
        ring == null -> null
        role == Role.HOST && phase == Phase.INCOMING -> RingKind.INCOMING
        role == Role.CLIENT && phase == Phase.OUTGOING && !audioInterrupted -> RingKind.RINGBACK
        else -> null
      }
    if (wanted == ringing) return
    ringing = wanted
    if (wanted == null) ringer.stop() else ringer.start(wanted)
  }

  private fun syncAudioRoute() {
    val applied = appliedRoute ?: return // no call audio
    val route = AudioRoutes.effective(AudioRoutes.available(presentRoutes), routeChoice)
    if (route == applied) return
    appliedRoute = route
    device.setAudioRoute(route)
  }

  private fun syncWindow() {
    val ringingOrCall = phase == Phase.OUTGOING || phase == Phase.INCOMING || pictureInPictureAllowed()
    val wanted =
      WindowPolicy(
        keepScreenOn = ringingOrCall,
        showWhenLocked = ringingOrCall,
        turnScreenOn = phase == Phase.INCOMING,
        pictureInPicture = pictureInPictureAllowed(),
        micEnabled = micEnabled,
      )
    if (wanted == windowPolicy) return
    windowPolicy = wanted
    ui.applyWindowPolicy(wanted)
  }

  /** In the foreground the in-app incoming screen is enough; otherwise a call-style notification. */
  private fun syncIncomingNotification() {
    val wanted =
      if (role == Role.HOST && phase == Phase.INCOMING && !appInForeground) peerName.ifEmpty { "Your peer" } else null
    if (wanted == incomingShownFor) return
    incomingShownFor = wanted
    if (wanted == null) ui.clearIncomingCall() else ui.showIncomingCall(wanted)
  }

  /** The session service runs while a room exists; it has camera/microphone types while a call does. */
  private fun desiredService(): ServiceSpec? {
    if (role == Role.NONE || phase == Phase.IDLE || phase == Phase.CONNECTING) return null
    val peer = peerName.ifEmpty { "your peer" }
    val text =
      when (phase) {
        Phase.HOSTING -> "Hosting room $roomId"
        Phase.JOINED -> "Connected to $peer"
        Phase.OUTGOING -> "Calling…"
        Phase.INCOMING -> "Incoming call from $peer"
        Phase.NEGOTIATING -> "Connecting the call…"
        Phase.IN_CALL -> "In call with $peer"
        else -> "Reconnecting…"
      }
    val action =
      when {
        call != null -> ServiceAction.END_CALL
        phase == Phase.INCOMING -> null // Decline/Accept live in the incoming-call notification
        role == Role.HOST -> ServiceAction.STOP_HOSTING
        else -> ServiceAction.LEAVE_ROOM
      }
    return ServiceSpec(text, media = call != null, action = action)
  }

  private fun syncService() {
    val wanted = desiredService()
    if (wanted == null) {
      if (serviceRunning || servicePending != null) device.stopSessionService()
      serviceRunning = false
      serviceMedia = false
      serviceShown = null
      servicePending = null
      serviceRefused = false
      return
    }
    if (servicePending != null) return // its answer publishes, which comes back here
    val typesChange = !serviceRunning || wanted.media != serviceMedia
    // After a refusal (typically camera/microphone types requested from the background) the next
    // attempt waits for the app to come to the foreground instead of repeating on every change.
    // A running service meanwhile keeps its previous types and gets its text updated.
    if (typesChange && !serviceRefused) {
      requestService(wanted)
    } else if (serviceRunning && wanted != serviceShown) {
      serviceShown = wanted
      device.updateSessionService(wanted)
    }
  }

  private fun requestService(spec: ServiceSpec) {
    val token = ++serviceRequests
    servicePending = token
    device.startSessionService(spec) { error ->
      event {
        if (servicePending != token) return@event // stopped or superseded meanwhile
        servicePending = null
        if (error == null) {
          serviceRunning = true
          serviceMedia = spec.media
          serviceShown = spec
          serviceRefused = false
        } else {
          serviceRefused = true
          log("session service refused (media=${spec.media}): ${error.message}")
          notice(
            NoticeKind.ERROR,
            if (spec.media) "The call may stop while the app is in the background: ${error.message}"
            else "Cove may be stopped while it is in the background: ${error.message}",
          )
        }
      }
    }
  }

  private fun notice(kind: NoticeKind, message: String, durationMs: Long = 0) {
    log("notice ${kind.wire}: $message")
    output.onNotice(CallNotice(kind, message, durationMs))
  }

  private fun schedule(delayMs: Long, task: () -> Unit): Cancellable =
    scheduler.schedule(delayMs) { event(task) }

  /** Runs a command; an unexpected exception rejects instead of escaping. Publishes afterwards. */
  private inline fun command(reply: Reply<*>, block: () -> Unit) {
    try {
      block()
    } catch (e: RuntimeException) {
      log("command failed: $e")
      reply.reject(ErrorCodes.STATE, "Internal error: ${e.message ?: e.javaClass.simpleName}")
    } finally {
      publish()
    }
  }

  /** Runs an event handler; an unexpected exception is reported instead of escaping. */
  private inline fun event(block: () -> Unit) {
    try {
      block()
    } catch (e: RuntimeException) {
      log("event handler failed: $e")
      notice(NoticeKind.ERROR, "Internal error: ${e.message ?: e.javaClass.simpleName}")
    } finally {
      publish()
    }
  }

  private fun describe(message: SignalMessage): String =
    when (message) {
      is SignalMessage.Offer -> "offer(restart=${message.restart}, ${message.sdp.length} chars)"
      is SignalMessage.Answer -> "answer(${message.sdp.length} chars)"
      is SignalMessage.Ice -> "ice(${message.candidate.candidate.take(48)}…)"
      is SignalMessage.Join -> "join(v=${message.v}, room=${message.roomId}, resume=${message.resume})"
      else -> SignalCodec.encode(message)
    }

  private companion object {
    /** Phases in which the room link (and maybe a call) is up and a drop means "reconnect". */
    val LINKED_PHASES =
      setOf(Phase.JOINED, Phase.OUTGOING, Phase.INCOMING, Phase.NEGOTIATING, Phase.IN_CALL)
    const val MAX_PENDING_CANDIDATES = 256
    const val MAX_NAME_BYTES = 63
    const val MIN_RETRY_MS = 1_000L
    val CONTROL_CHARS = Regex("\\p{Cntrl}")
    const val LOCAL_NETWORK_DENIED =
      "Cove needs the local network permission to reach the other phone"
    const val MEDIA_PERMISSIONS_MISSING = "Camera and microphone permissions are required for a call"
  }
}
