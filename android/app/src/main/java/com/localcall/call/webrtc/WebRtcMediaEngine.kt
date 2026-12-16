package com.localcall.call.webrtc

import android.content.Context
import android.util.Log
import com.localcall.call.Facing
import com.localcall.call.IceCandidateInfo
import com.localcall.call.IceState
import com.localcall.call.MediaEngine
import com.localcall.call.MediaSettings
import com.localcall.localpeer.ControlLoop
import org.webrtc.AddIceObserver
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEnumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.CandidatePairChangeEvent
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * [MediaEngine] on libwebrtc: camera (Camera2, front by default, 640x480@24), microphone and one
 * peer connection per call.
 *
 * Threading: all state lives on a dedicated media thread ("Cove-media"); every command is posted
 * there, so creation and disposal never run on the main thread and the call controller's thread
 * never blocks on the camera (stopCapture waits for the device to close). libwebrtc invokes its
 * observers on its own signaling/camera threads; those hop to the media thread before touching
 * state, and we never call back into a peer connection from inside its own observer. Results go
 * to the controller's thread through [deliver], tagged with the call id.
 */
internal class WebRtcMediaEngine(
  context: Context,
  /** Runs a task on the call controller's thread. */
  private val deliver: (() -> Unit) -> Unit,
  private val runtime: WebRtcRuntime = WebRtcRuntime,
) : MediaEngine {
  private val appContext = context.applicationContext
  private val thread = ControlLoop("Cove-media")
  private val enumerator: CameraEnumerator by lazy {
    // Camera2 unless the device only offers the LEGACY camera2 level, which behaves worse there.
    if (Camera2Enumerator.isSupported(appContext)) Camera2Enumerator(appContext) else Camera1Enumerator(true)
  }

  // Media-thread confined.
  private var session: Session? = null

  private inner class CameraEvents(private val session: Session) : CameraVideoCapturer.CameraEventsHandler {
    override fun onCameraError(error: String?) = lost("Camera error: $error")

    override fun onCameraDisconnected() = lost("The camera was taken by the system or another app")

    override fun onCameraFreezed(error: String?) {
      Log.w(TAG, "Camera froze: $error")
    }

    override fun onCameraOpening(cameraName: String?) {
      Log.d(TAG, "Opening camera $cameraName")
    }

    override fun onFirstFrameAvailable() =
      onMediaThread { if (isCurrent()) session.emit { onLocalVideo(session.callId, true) } }

    override fun onCameraClosed() {
      Log.d(TAG, "Camera closed")
    }

    private fun lost(message: String) =
      onMediaThread {
        if (!isCurrent()) return@onMediaThread
        stopCamera(session) // the capturer is dead; a recovery creates a new one
        session.emit {
          onLocalVideo(session.callId, false)
          onCameraFailure(session.callId, message)
        }
      }

    // Events of a capturer we already stopped (or of an ended call) are ignored.
    private fun isCurrent() = this@WebRtcMediaEngine.session === session && session.camera?.events === this
  }

  private class CameraCapture(
    val capturer: CameraVideoCapturer,
    val helper: SurfaceTextureHelper,
    val events: CameraVideoCapturer.CameraEventsHandler,
    var deviceName: String,
  )

  private inner class Session(
    val callId: Int,
    val listener: MediaEngine.Listener,
    val factory: PeerConnectionFactory,
    val audioSource: AudioSource,
    val audioTrack: AudioTrack,
    val videoSource: VideoSource,
    val videoTrack: VideoTrack,
    settings: MediaSettings,
  ) {
    var micEnabled = settings.micEnabled
    var cameraEnabled = settings.cameraEnabled
    var facing = settings.facing
    var audioSuspended = settings.audioSuspended
    var camera: CameraCapture? = null
    var peer: PeerConnection? = null

    fun emit(event: MediaEngine.Listener.() -> Unit) = deliver { listener.event() }

    fun applyAudioState() {
      audioTrack.setEnabled(micEnabled && !audioSuspended)
      // Recording/playout pause the shared audio device: during a phone call we release the
      // microphone and stay silent instead of only muting our track.
      peer?.setAudioRecording(!audioSuspended)
      peer?.setAudioPlayout(!audioSuspended)
    }
  }

  // ---- Local media -------------------------------------------------------------------------

  override fun start(callId: Int, settings: MediaSettings, listener: MediaEngine.Listener) =
    onMediaThread {
      session?.let {
        Log.w(TAG, "Media of call ${it.callId} was still alive; releasing it")
        session = null
        dispose(it)
      }
      val created =
        try {
          createSession(callId, listener, settings)
        } catch (e: Exception) {
          fail(callId, listener, e)
          return@onMediaThread
        } catch (e: LinkageError) { // libwebrtc's native library could not load
          fail(callId, listener, e)
          return@onMediaThread
        }
      session = created
      created.applyAudioState()
      created.videoTrack.setEnabled(created.cameraEnabled)
      if (created.cameraEnabled) startCamera(created)
    }

  private fun fail(callId: Int, listener: MediaEngine.Listener, error: Throwable) {
    Log.e(TAG, "Could not start call media", error)
    deliver { listener.onMediaFailure(callId, "Could not start camera and microphone: ${error.message ?: error}") }
  }

  private fun createSession(callId: Int, listener: MediaEngine.Listener, settings: MediaSettings): Session {
    val factory = runtime.factory(appContext)
    var audioSource: AudioSource? = null
    var audioTrack: AudioTrack? = null
    var videoSource: VideoSource? = null
    try {
      audioSource = factory.createAudioSource(MediaConstraints())
      audioTrack = factory.createAudioTrack(AUDIO_TRACK_ID, audioSource)
      videoSource = factory.createVideoSource(/* isScreencast = */ false)
      val videoTrack = factory.createVideoTrack(VIDEO_TRACK_ID, videoSource)
      return Session(callId, listener, factory, audioSource, audioTrack, videoSource, videoTrack, settings)
    } catch (e: RuntimeException) {
      audioTrack?.dispose()
      audioSource?.dispose()
      videoSource?.dispose()
      throw e
    }
  }

  private fun startCamera(s: Session) {
    if (s.camera != null) return
    val names =
      try {
        enumerator.deviceNames.toList()
      } catch (e: RuntimeException) { // CameraAccessException wrapped, SecurityException
        Log.w(TAG, "Could not list cameras", e)
        emptyList()
      }
    val name =
      names.firstOrNull { isFacing(it, s.facing) } ?: names.firstOrNull()
        ?: return s.emit { onCameraFailure(s.callId, "This device has no camera") }
    val helper = SurfaceTextureHelper.create(CAMERA_THREAD, runtime.eglContext(appContext))
    if (helper == null) {
      s.emit { onCameraFailure(s.callId, "Could not create the camera texture") }
      return
    }
    val events = CameraEvents(s)
    var capturer: CameraVideoCapturer? = null
    try {
      capturer = enumerator.createCapturer(name, events)
      capturer.initialize(helper, appContext, s.videoSource.capturerObserver)
      capturer.startCapture(CAPTURE_WIDTH, CAPTURE_HEIGHT, CAPTURE_FPS)
    } catch (e: RuntimeException) {
      Log.e(TAG, "Could not start camera $name", e)
      quietly("capturer") { capturer?.dispose() }
      quietly("texture helper") { helper.dispose() }
      s.emit { onCameraFailure(s.callId, "Could not start the camera: ${e.message}") }
      return
    }
    s.camera = CameraCapture(capturer, helper, events, name)
    s.facing = if (enumerator.isFrontFacing(name)) Facing.FRONT else Facing.BACK
    runtime.sinks.setTrack(VideoSinkRegistry.Source.LOCAL, s.videoTrack)
  }

  /** Stops and frees the capturer; the camera device is closed when stopCapture returns. */
  private fun stopCamera(s: Session) {
    val camera = s.camera ?: return
    s.camera = null
    runtime.sinks.setTrack(VideoSinkRegistry.Source.LOCAL, null)
    try {
      camera.capturer.stopCapture()
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
    } catch (e: RuntimeException) {
      Log.w(TAG, "stopCapture failed", e)
    }
    quietly("capturer") { camera.capturer.dispose() }
    // The helper's thread delivered the capturer's frames; it goes after the capturer.
    quietly("texture helper") { camera.helper.dispose() }
  }

  override fun setMicEnabled(callId: Int, enabled: Boolean) =
    onSession(callId) { s ->
      s.micEnabled = enabled
      s.applyAudioState()
    }

  override fun setAudioSuspended(callId: Int, suspended: Boolean) =
    onSession(callId) { s ->
      s.audioSuspended = suspended
      s.applyAudioState()
    }

  override fun setCameraEnabled(callId: Int, enabled: Boolean, facing: Facing) =
    onSession(callId) { s ->
      s.cameraEnabled = enabled
      s.videoTrack.setEnabled(enabled) // disabled: the peer gets black frames, not a frozen one
      if (enabled) {
        if (s.camera == null) s.facing = facing
        startCamera(s)
      } else {
        stopCamera(s)
        s.emit { onLocalVideo(s.callId, false) }
      }
    }

  override fun restartCamera(callId: Int) =
    onSession(callId) { s ->
      if (!s.cameraEnabled) return@onSession
      stopCamera(s)
      startCamera(s)
    }

  override fun switchCamera(callId: Int, target: Facing, onResult: (Result<Facing>) -> Unit) =
    onSession(callId, orElse = { deliver { onResult(Result.failure(IllegalStateException("The call ended"))) } }) { s ->
      val camera = s.camera
      if (camera == null) {
        s.facing = target // applies when the camera starts again
        deliver { onResult(Result.success(target)) }
        return@onSession
      }
      val name = enumerator.deviceNames.firstOrNull { it != camera.deviceName && isFacing(it, target) }
      if (name == null) {
        deliver { onResult(Result.failure(NoSuchElementException("This device has no ${target.wire} camera"))) }
        return@onSession
      }
      camera.capturer.switchCamera(
        object : CameraVideoCapturer.CameraSwitchHandler {
          override fun onCameraSwitchDone(isFrontCamera: Boolean) =
            onMediaThread {
              val facing = if (isFrontCamera) Facing.FRONT else Facing.BACK
              if (s.camera === camera) {
                camera.deviceName = name
                s.facing = facing
              }
              deliver { onResult(Result.success(facing)) }
            }

          override fun onCameraSwitchError(error: String?) =
            deliver { onResult(Result.failure(IllegalStateException("Camera switch failed: $error"))) }
        },
        name,
      )
    }

  private fun isFacing(name: String, facing: Facing): Boolean =
    if (facing == Facing.FRONT) enumerator.isFrontFacing(name) else enumerator.isBackFacing(name)

  // ---- Peer connection ---------------------------------------------------------------------

  override fun openPeer(callId: Int) =
    onSession(callId) { s ->
      if (s.peer != null) return@onSession
      val config =
        PeerConnection.RTCConfiguration(emptyList()).apply {
          sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
          // No STUN/TURN: only host candidates exist, which is all a LAN needs.
          iceTransportsType = PeerConnection.IceTransportsType.ALL
          bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
          rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
          tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
          // Skip cellular interfaces; the peer is on the same Wi-Fi or hotspot.
          candidateNetworkPolicy = PeerConnection.CandidateNetworkPolicy.LOW_COST
          // Keep gathering when interfaces change, so an ICE restart after a Wi-Fi switch has
          // fresh candidates.
          continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
          keyType = PeerConnection.KeyType.ECDSA
        }
      val peer = s.factory.createPeerConnection(config, Observer(s))
      if (peer == null) {
        s.emit { onMediaFailure(s.callId, "Could not create the peer connection") }
        return@onSession
      }
      peer.addTrack(s.audioTrack, listOf(STREAM_ID))
      peer.addTrack(s.videoTrack, listOf(STREAM_ID))
      s.peer = peer
      s.applyAudioState()
    }

  override fun createOffer(callId: Int, iceRestart: Boolean, onResult: (Result<String>) -> Unit) =
    withPeer(callId, onResult) { s, peer ->
      if (iceRestart) peer.restartIce()
      createSdp(s, peer, offer = true, onResult) { offer -> setLocal(s, peer, offer, onResult) }
    }

  override fun acceptOffer(callId: Int, sdp: String, onResult: (Result<String>) -> Unit) =
    withPeer(callId, onResult) { s, peer ->
      val offer = SessionDescription(SessionDescription.Type.OFFER, sdp)
      peer.setRemoteDescription(
        sdpObserver(s, peer, onResult) {
          createSdp(s, peer, offer = false, onResult) { answer -> setLocal(s, peer, answer, onResult) }
        },
        offer,
      )
    }

  override fun acceptAnswer(callId: Int, sdp: String, onResult: (Result<Unit>) -> Unit) =
    withPeer(callId, onResult) { s, peer ->
      peer.setRemoteDescription(
        sdpObserver(s, peer, onResult) { deliver { onResult(Result.success(Unit)) } },
        SessionDescription(SessionDescription.Type.ANSWER, sdp),
      )
    }

  override fun addRemoteCandidate(callId: Int, candidate: IceCandidateInfo) =
    onSession(callId) { s ->
      // An empty mid makes libwebrtc match the candidate by m-line index.
      val ice = IceCandidate(candidate.sdpMid.orEmpty(), candidate.sdpMLineIndex, candidate.candidate)
      s.peer?.addIceCandidate(
        ice,
        object : AddIceObserver {
          override fun onAddSuccess() = Unit

          // Typically a candidate of a previous ICE generation after a restart: harmless.
          override fun onAddFailure(error: String?) {
            Log.d(TAG, "Remote candidate rejected: $error")
          }
        },
      )
    }

  private fun createSdp(
    s: Session,
    peer: PeerConnection,
    offer: Boolean,
    onResult: (Result<String>) -> Unit,
    then: (SessionDescription) -> Unit,
  ) {
    val observer =
      object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) =
          onMediaThread { if (s.peer === peer) then(description) }

        override fun onCreateFailure(error: String?) =
          deliver { onResult(Result.failure(IllegalStateException("Could not create the SDP: $error"))) }

        override fun onSetSuccess() = Unit

        override fun onSetFailure(error: String?) = Unit
      }
    if (offer) peer.createOffer(observer, MediaConstraints()) else peer.createAnswer(observer, MediaConstraints())
  }

  private fun setLocal(s: Session, peer: PeerConnection, description: SessionDescription, onResult: (Result<String>) -> Unit) =
    peer.setLocalDescription(
      sdpObserver(s, peer, onResult) { deliver { onResult(Result.success(description.description)) } },
      description,
    )

  /** For set{Local,Remote}Description: [then] runs on the media thread if the peer is still current. */
  private fun <T> sdpObserver(
    s: Session,
    peer: PeerConnection,
    onResult: (Result<T>) -> Unit,
    then: () -> Unit,
  ): SdpObserver =
    object : SdpObserver {
      override fun onSetSuccess() = onMediaThread { if (s.peer === peer) then() }

      override fun onSetFailure(error: String?) =
        deliver { onResult(Result.failure(IllegalStateException("Could not apply the SDP: $error"))) }

      override fun onCreateSuccess(description: SessionDescription?) = Unit

      override fun onCreateFailure(error: String?) = Unit
    }

  private inner class Observer(private val s: Session) : PeerConnection.Observer {
    // These run on libwebrtc's signaling thread. Candidates and ICE states only need the call
    // id, so they go straight to the controller, which drops those of an ended call.
    override fun onIceCandidate(candidate: IceCandidate) =
      s.emit { onLocalCandidate(s.callId, IceCandidateInfo(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex)) }

    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) =
      s.emit { onIceState(s.callId, state.toIceState()) }

    override fun onTrack(transceiver: RtpTransceiver) =
      onMediaThread {
        if (session !== s || s.peer == null) return@onMediaThread
        if (transceiver.mediaType != MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO) return@onMediaThread
        val track = transceiver.receiver.track() as? VideoTrack ?: return@onMediaThread
        runtime.sinks.setTrack(VideoSinkRegistry.Source.REMOTE, track)
        s.emit { onRemoteVideo(s.callId, true) }
      }

    override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent) {
      Log.d(TAG, "ICE pair: ${event.local?.sdp} <-> ${event.remote?.sdp}")
    }

    override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit

    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit

    override fun onAddStream(stream: MediaStream?) = Unit

    override fun onRemoveStream(stream: MediaStream?) = Unit

    override fun onDataChannel(channel: DataChannel?) = Unit

    // The host offers explicitly; renegotiation is driven by the signaling protocol.
    override fun onRenegotiationNeeded() = Unit

    override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
  }

  // ---- Teardown ----------------------------------------------------------------------------

  override fun stop(callId: Int) =
    onMediaThread {
      val s = session?.takeIf { it.callId == callId } ?: return@onMediaThread
      session = null
      dispose(s)
    }

  /**
   * Order matters: views first (nothing may hold a track we dispose), then the peer connection
   * (stops RTP, closes transports and disposes the remote tracks its receivers own), then the
   * camera (stopCapture closes the device, so the camera indicator goes off), then our tracks
   * and their sources. Each step is guarded so one failure cannot leak the rest.
   */
  private fun dispose(s: Session) {
    runtime.sinks.setTrack(VideoSinkRegistry.Source.REMOTE, null)
    runtime.sinks.setTrack(VideoSinkRegistry.Source.LOCAL, null)
    s.peer?.let { peer ->
      s.peer = null
      quietly("peer connection") { peer.dispose() }
    }
    stopCamera(s)
    quietly("video track") { s.videoTrack.dispose() }
    quietly("audio track") { s.audioTrack.dispose() }
    quietly("video source") { s.videoSource.dispose() }
    quietly("audio source") { s.audioSource.dispose() }
    Log.i(TAG, "Released media of call ${s.callId}")
  }

  /** Module teardown: release the current call (if any), then end the media thread. */
  fun release() {
    onMediaThread {
      session?.let {
        session = null
        dispose(it)
      }
    }
    thread.shutdown() // the release just posted still runs
  }

  // ---- Helpers -----------------------------------------------------------------------------

  private fun onMediaThread(task: () -> Unit) {
    val posted =
      thread.post {
        try {
          task()
        } catch (e: LinkageError) {
          Log.e(TAG, "Media task failed", e)
        }
      }
    if (!posted) Log.d(TAG, "Media thread is gone; dropping a task")
  }

  private fun onSession(callId: Int, orElse: () -> Unit = {}, task: (Session) -> Unit) =
    onMediaThread {
      val s = session?.takeIf { it.callId == callId }
      if (s == null) orElse() else task(s)
    }

  private fun <T> withPeer(callId: Int, onResult: (Result<T>) -> Unit, task: (Session, PeerConnection) -> Unit) =
    onSession(callId, orElse = { /* call ended: nobody waits for this result */ }) { s ->
      val peer = s.peer
      if (peer == null) {
        deliver { onResult(Result.failure(IllegalStateException("No peer connection"))) }
      } else {
        task(s, peer)
      }
    }

  private inline fun quietly(what: String, block: () -> Unit) {
    try {
      block()
    } catch (e: RuntimeException) {
      Log.w(TAG, "Disposing the $what failed", e)
    }
  }

  private fun PeerConnection.IceConnectionState.toIceState(): IceState =
    when (this) {
      PeerConnection.IceConnectionState.NEW -> IceState.NEW
      PeerConnection.IceConnectionState.CHECKING -> IceState.CHECKING
      PeerConnection.IceConnectionState.CONNECTED -> IceState.CONNECTED
      PeerConnection.IceConnectionState.COMPLETED -> IceState.COMPLETED
      PeerConnection.IceConnectionState.DISCONNECTED -> IceState.DISCONNECTED
      PeerConnection.IceConnectionState.FAILED -> IceState.FAILED
      PeerConnection.IceConnectionState.CLOSED -> IceState.CLOSED
    }

  private companion object {
    const val CAPTURE_WIDTH = 640
    const val CAPTURE_HEIGHT = 480
    const val CAPTURE_FPS = 24
    const val CAMERA_THREAD = "Cove-camera"
    const val STREAM_ID = "cove"
    const val AUDIO_TRACK_ID = "cove-audio"
    const val VIDEO_TRACK_ID = "cove-video"
  }
}
