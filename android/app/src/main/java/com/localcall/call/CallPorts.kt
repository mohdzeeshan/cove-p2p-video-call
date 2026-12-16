package com.localcall.call

import java.io.IOException

/*
 * The seams between the call state machine ([CallController]) and the world. Everything the
 * controller needs from Android, sockets and WebRTC goes through these small interfaces, so the
 * controller is plain Kotlin and is unit-tested on the JVM with fakes.
 *
 * Threading contract for every port: the controller calls it on its own thread, and every
 * callback or event a port produces is delivered back on that same thread (implementations hop
 * there themselves). The controller therefore needs no locks.
 */

/** The controller's thread: one serial executor with timers. */
internal interface CallScheduler {
  fun post(task: () -> Unit)

  fun schedule(delayMs: Long, task: () -> Unit): Cancellable

  /** Monotonic time, for timeouts. */
  fun monotonicMs(): Long

  /** Wall-clock time (Date.now() scale), for `callStartedAtMs`. */
  fun wallClockMs(): Long
}

internal fun interface Cancellable {
  fun cancel()
}

internal sealed interface ConnectOutcome {
  /** The socket is up; its `onSignalingConnected` event was delivered just before this. */
  data object Connected : ConnectOutcome

  /** Another connection is still open or opening. */
  data object AlreadyConnected : ConnectOutcome

  data class Failed(val message: String) : ConnectOutcome
}

/**
 * The signaling socket (SignalingTransport): one listening server (host) and at most one peer
 * connection. Connection events go to [CallController.onSignalingConnected] and friends.
 */
internal interface SignalingPort {
  /** Binds the server (preferred port, else any free one). @return the port. */
  @Throws(IOException::class)
  fun startServer(): Int

  fun stopServer()

  fun connect(host: String, port: Int, onResult: (ConnectOutcome) -> Unit)

  /** Queues one line on [connectionId] (dropped if that connection is gone). Lines keep their order. */
  fun send(connectionId: Int, line: String)

  /**
   * Gracefully closes [connectionId] (lines already queued are still delivered), or, when null,
   * any open connection and any connect in flight.
   */
  fun close(connectionId: Int?)
}

/** NSD advertising and browsing. Found/lost hosts go to [CallController.onHostFound]/[CallController.onHostLost]. */
internal interface DiscoveryPort {
  /** Registers (or re-registers) the service; the result carries the final service name. */
  fun advertise(name: String, port: Int, attributes: Map<String, String>, onResult: (Result<String>) -> Unit)

  fun stopAdvertising()

  /** Starts browsing, or restarts it (hosts still present are reported again). Null = started. */
  fun startBrowsing(onResult: (Throwable?) -> Unit)

  fun stopBrowsing()
}

internal enum class AudioFocusChange {
  /** Another app took focus for a while (e.g. a phone call). */
  LOSS_TRANSIENT,
  /** Another app took focus for good; we must ask again ourselves. */
  LOSS,
  GAIN,
}

/** The button of the session notification. */
internal enum class ServiceAction {
  /** Host: stop hosting (ends the room). */
  STOP_HOSTING,
  /** Client: leave the room. */
  LEAVE_ROOM,
  /** End (or cancel) the current call; the room stays. */
  END_CALL,
}

/**
 * What the session foreground service should look like. It runs while a room exists (hosting,
 * joined, ringing, calls, reconnecting). [media] adds the camera and microphone service types,
 * which Android only grants while the app is in the foreground.
 */
internal data class ServiceSpec(val text: String, val media: Boolean, val action: ServiceAction?)

/** Android device services: permissions, network, call audio, the foreground service. */
internal interface DeviceServices {
  fun hasCallPermissions(): Boolean

  /** API 37+: ACCESS_LOCAL_NETWORK is not granted. */
  fun isLocalNetworkPermissionDenied(): Boolean

  fun defaultDisplayName(): String

  fun network(): NetworkState

  /**
   * MODE_IN_COMMUNICATION, audio focus and the output [route] for a call. Focus changes come back
   * through [CallController.onAudioFocusChanged]; the output devices that exist come back through
   * [CallController.onAudioRoutesChanged] (also outside calls). @return false if focus was
   * refused (e.g. during a phone call).
   */
  fun startCallAudio(route: AudioRoute): Boolean

  fun stopCallAudio()

  /** Plays call audio through [route] (only called while call audio is on). */
  fun setAudioRoute(route: AudioRoute)

  /** Asks for focus again after a permanent loss; re-applies mode and route when granted. */
  fun requestAudioFocusAgain(): Boolean

  /**
   * Media flows (again): re-applies MODE_IN_COMMUNICATION and the route. Android resets the mode
   * of an app that holds it without playing or recording for a few seconds.
   */
  fun refreshCallAudio()

  /**
   * Starts the session foreground service, or, if it runs, changes its types (and notification)
   * to [spec]. [onResult] gets null once it runs as specified. On an error a running service
   * keeps its previous types.
   */
  fun startSessionService(spec: ServiceSpec, onResult: (Throwable?) -> Unit)

  /** Replaces the notification of the running service (same types). */
  fun updateSessionService(spec: ServiceSpec)

  fun stopSessionService()
}

internal enum class RingKind {
  /** Host: the device's ringtone and vibration, as the ringer mode allows. */
  INCOMING,
  /** Caller: the ringback tone through the call audio path. */
  RINGBACK,
}

/** Ring sounds. Implementations must stop at once and may be called with the same state again. */
internal interface Ringer {
  /** Starts [kind], replacing whatever plays. */
  fun start(kind: RingKind)

  fun stop()
}

/** How the activity window behaves for the current state. Applied on the main thread. */
internal data class WindowPolicy(
  /** FLAG_KEEP_SCREEN_ON: while a call rings or exists. */
  val keepScreenOn: Boolean,
  /** setShowWhenLocked: the call UI may show over the lock screen (ringing or in a call). */
  val showWhenLocked: Boolean,
  /** setTurnScreenOn: the activity wakes the screen when it comes up (incoming ring only). */
  val turnScreenOn: Boolean,
  /** Picture-in-picture is armed (auto-enter on leaving the app) and may be entered. */
  val pictureInPicture: Boolean,
  /** For the mute/unmute action of the picture-in-picture window. */
  val micEnabled: Boolean,
) {
  companion object {
    val NONE = WindowPolicy(false, false, false, false, true)
  }
}

/** The activity window and the incoming-call notification. */
internal interface CallUi {
  fun applyWindowPolicy(policy: WindowPolicy)

  fun isPictureInPictureSupported(): Boolean

  /** Enters picture-in-picture now. [onResult] gets null on success. */
  fun enterPictureInPicture(onResult: (Throwable?) -> Unit)

  /** Posts (or replaces) the high-priority incoming-call notification with Decline and Accept. */
  fun showIncomingCall(callerName: String)

  fun clearIncomingCall()
}

internal enum class IceState {
  NEW,
  CHECKING,
  CONNECTED,
  COMPLETED,
  DISCONNECTED,
  FAILED,
  CLOSED,
}

internal data class MediaSettings(
  val micEnabled: Boolean,
  val cameraEnabled: Boolean,
  val facing: Facing,
  val audioSuspended: Boolean,
)

/**
 * Camera, microphone and the WebRTC peer connection of one call, identified by `callId`.
 * Commands are asynchronous and keep their order; commands for a call that is no longer the
 * engine's current one are ignored. Events carry the call id so the controller can drop stale
 * ones.
 */
internal interface MediaEngine {
  interface Listener {
    fun onLocalCandidate(callId: Int, candidate: IceCandidateInfo)

    fun onIceState(callId: Int, state: IceState)

    /** The camera delivers frames (true), or stopped (false). */
    fun onLocalVideo(callId: Int, capturing: Boolean)

    fun onRemoteVideo(callId: Int, available: Boolean)

    /** The camera failed or was taken away (e.g. by the system while in the background). */
    fun onCameraFailure(callId: Int, message: String)

    /** The engine could not start at all (native library, factory). The call cannot go on. */
    fun onMediaFailure(callId: Int, message: String)
  }

  /** Creates the local audio/video tracks and starts the camera (preview). */
  fun start(callId: Int, settings: MediaSettings, listener: Listener)

  /** Creates the peer connection (Unified Plan, no ICE servers) with the local tracks. */
  fun openPeer(callId: Int)

  /** createOffer + setLocalDescription. */
  fun createOffer(callId: Int, iceRestart: Boolean, onResult: (Result<String>) -> Unit)

  /** setRemoteDescription(offer) + createAnswer + setLocalDescription. */
  fun acceptOffer(callId: Int, sdp: String, onResult: (Result<String>) -> Unit)

  /** setRemoteDescription(answer). */
  fun acceptAnswer(callId: Int, sdp: String, onResult: (Result<Unit>) -> Unit)

  fun addRemoteCandidate(callId: Int, candidate: IceCandidateInfo)

  fun setMicEnabled(callId: Int, enabled: Boolean)

  /** Stops (false) or restarts (true) the camera itself, not just the track. */
  fun setCameraEnabled(callId: Int, enabled: Boolean, facing: Facing)

  fun switchCamera(callId: Int, target: Facing, onResult: (Result<Facing>) -> Unit)

  /** Audio interruption: mic track off, playout and recording paused (true), or restored. */
  fun setAudioSuspended(callId: Int, suspended: Boolean)

  /** Reopens the camera after it was taken away. */
  fun restartCamera(callId: Int)

  /** Releases everything of the call: peer connection, camera, tracks, sources. */
  fun stop(callId: Int)
}

/** What the controller reports to React Native. */
internal interface CallOutput {
  fun onState(snapshot: CallSnapshot)

  fun onNotice(notice: CallNotice)

  fun onHostFound(host: DiscoveredHost)

  fun onHostLost(serviceName: String)
}

internal data class CallTimings(
  val ringTimeoutMs: Long = 45_000,
  /** A call-cancel this close to the ring timeout is the client's unanswered timer, not a cancel. */
  val unansweredToleranceMs: Long = 1_000,
  val reconnectWindowMs: Long = 30_000,
  val backoffMs: List<Long> = listOf(500, 1_000, 2_000, 4_000),
  /** Pause before redialing a host that still holds our stale socket. */
  val busyRetryMs: Long = 1_500,
  /** ICE 'disconnected' often heals by itself; only react if it lasts this long. */
  val iceDisconnectGraceMs: Long = 4_000,
  /** Re-send interval for restart offers / restart-request while the socket is up. */
  val iceRestartRetryMs: Long = 6_000,
  /** Host: a socket that never sends join is dropped. Client: a join that is never answered fails. */
  val joinTimeoutMs: Long = 8_000,
  /** Media never connected after accept, and ICE never reported failure either. */
  val negotiationTimeoutMs: Long = 30_000,
  val readvertiseDelayMs: Long = 1_500,
  val cameraRetryMs: Long = 2_000,
) {
  fun backoff(attempt: Int): Long = backoffMs[attempt.coerceIn(0, backoffMs.size - 1)]
}
