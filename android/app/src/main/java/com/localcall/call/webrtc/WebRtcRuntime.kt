package com.localcall.call.webrtc

import android.content.Context
import android.media.AudioAttributes
import android.util.Log
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule

internal const val TAG = "CoveCall"

/**
 * Process-wide WebRTC objects: one EGL context shared by the encoder, decoder, camera and every
 * renderer, one [PeerConnectionFactory], and the [VideoSinkRegistry] that connects views to
 * tracks. Created lazily on first use and kept for the life of the process: they are expensive
 * to create, hold no camera or microphone by themselves (the audio device module only records
 * and plays while a peer connection uses it), and the EGL context must outlive every renderer,
 * including views that React Native recreates. Everything per call is released per call by
 * [WebRtcMediaEngine].
 *
 * Thread-safe: views ask for the EGL context on the main thread, the media thread for the
 * factory.
 */
internal object WebRtcRuntime {
  val sinks = VideoSinkRegistry()

  private val lock = Any()
  private var initialized = false
  private var eglBase: EglBase? = null
  private var factory: PeerConnectionFactory? = null

  fun eglContext(context: Context): EglBase.Context = synchronized(lock) { egl(context).eglBaseContext }

  /** @throws Throwable (UnsatisfiedLinkError and friends) if libwebrtc cannot load. */
  fun factory(context: Context): PeerConnectionFactory =
    synchronized(lock) {
      factory?.let { return it }
      val appContext = context.applicationContext
      val eglContext = egl(appContext).eglBaseContext
      // Hardware echo cancellation / noise suppression where the device has them; WebRTC's
      // software processing covers the rest.
      val adm =
        JavaAudioDeviceModule.builder(appContext)
          .setUseHardwareAcousticEchoCanceler(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
          .setUseHardwareNoiseSuppressor(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
          .setAudioAttributes(
            AudioAttributes.Builder()
              .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
              .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
              .build()
          )
          .setAudioRecordErrorCallback(AudioErrors)
          .setAudioTrackErrorCallback(AudioErrors)
          .createAudioDeviceModule()
      val created =
        PeerConnectionFactory.builder()
          .setAudioDeviceModule(adm)
          // Hardware codecs where available, software (VP8/VP9/AV1) as fallback.
          .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglContext, true, true))
          .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglContext))
          .createPeerConnectionFactory()
      // The factory holds its own reference to the native audio device module.
      adm.release()
      factory = created
      created
    }

  private fun egl(context: Context): EglBase {
    ensureInitialized(context)
    return eglBase ?: EglBase.create().also { eglBase = it }
  }

  private fun ensureInitialized(context: Context) {
    if (initialized) return
    PeerConnectionFactory.initialize(
      PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
        .createInitializationOptions()
    )
    initialized = true
  }

  private object AudioErrors :
    JavaAudioDeviceModule.AudioRecordErrorCallback, JavaAudioDeviceModule.AudioTrackErrorCallback {
    override fun onWebRtcAudioRecordInitError(message: String?) = log("record init", message)

    override fun onWebRtcAudioRecordStartError(
      code: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
      message: String?,
    ) = log("record start ($code)", message)

    override fun onWebRtcAudioRecordError(message: String?) = log("record", message)

    override fun onWebRtcAudioTrackInitError(message: String?) = log("playout init", message)

    override fun onWebRtcAudioTrackStartError(
      code: JavaAudioDeviceModule.AudioTrackStartErrorCode?,
      message: String?,
    ) = log("playout start ($code)", message)

    override fun onWebRtcAudioTrackError(message: String?) = log("playout", message)

    private fun log(what: String, message: String?) {
      Log.e(TAG, "WebRTC audio $what error: $message")
    }
  }
}
