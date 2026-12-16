package com.localcall.localpeer

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.localcall.call.RingKind
import com.localcall.call.Ringer

/**
 * Ring sounds on their own thread ("Cove-ringer"), so opening the ringtone never blocks the call
 * thread and start/stop keep their order.
 *
 * - [RingKind.INCOMING]: the device's default ringtone (looping, USAGE_NOTIFICATION_RINGTONE)
 *   plus a repeating vibration, as the ringer mode allows: silent = neither, vibrate = vibration
 *   only. Do Not Disturb is left to the system, which mutes the ring stream; our own vibration
 *   only checks the ringer mode. While the sound plays we hold transient audio focus so music
 *   pauses (Android 15+ grants focus to a background app only with a foreground service, which
 *   the session service provides).
 * - [RingKind.RINGBACK]: a 425 Hz tone, 1 s on and 4 s off (the cadence of ToneGenerator's
 *   TONE_SUP_RINGTONE), from a looping AudioTrack with USAGE_VOICE_COMMUNICATION. The caller has
 *   already set MODE_IN_COMMUNICATION and the route, so the tone plays where the call will and
 *   follows the call volume. It is a Java AudioTrack on purpose: Android resets
 *   MODE_IN_COMMUNICATION about 6 s after the mode owner stops playing and recording, and a
 *   native ToneGenerator does not count as playing (on the API 35 emulator the mode fell back to
 *   MODE_NORMAL 6 s into an outgoing ring). The AudioTrack is a registered player for the whole
 *   ring, silences included, so the mode and the communication route hold until the call starts.
 */
internal class CallRinger(context: Context) : Ringer {
  private val appContext = context.applicationContext
  private val audioManager: AudioManager? = appContext.getSystemService(AudioManager::class.java)
  private val thread = HandlerThread("Cove-ringer").apply { start() }
  private val handler = Handler(thread.looper)

  // Ringer thread only.
  private var ringtone: Ringtone? = null
  private var ringback: AudioTrack? = null
  private var vibrator: Vibrator? = null
  private var focusRequest: AudioFocusRequest? = null

  /** Below API 28 a Ringtone cannot loop by itself: restart it when it ends. */
  private val keepLooping =
    object : Runnable {
      override fun run() {
        val r = ringtone ?: return
        if (!r.isPlaying) r.play()
        handler.postDelayed(this, LOOP_CHECK_MS)
      }
    }

  override fun start(kind: RingKind) {
    handler.post {
      stopNow()
      when (kind) {
        RingKind.INCOMING -> startRingtone()
        RingKind.RINGBACK -> startRingback()
      }
    }
  }

  override fun stop() {
    handler.post { stopNow() }
  }

  fun release() {
    handler.post {
      stopNow()
      thread.quitSafely()
    }
  }

  private fun startRingtone() {
    val mode = audioManager?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
    Log.i(TAG, "Ringing (ringer mode $mode)")
    if (mode == AudioManager.RINGER_MODE_SILENT) return
    if (mode == AudioManager.RINGER_MODE_NORMAL) playRingtone()
    vibrate()
  }

  private fun playRingtone() {
    // The settings URI resolves to the user's current ringtone (served from the settings
    // provider's cache, so no media permission is involved). "None" plays nothing.
    val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
    val r =
      try {
        RingtoneManager.getRingtone(appContext, uri)
      } catch (e: RuntimeException) {
        Log.w(TAG, "No ringtone: ${e.message}")
        null
      } ?: return
    r.audioAttributes = RINGTONE_ATTRIBUTES
    if (Build.VERSION.SDK_INT >= 28) r.isLooping = true
    requestFocus()
    try {
      r.play()
    } catch (e: RuntimeException) {
      Log.w(TAG, "Ringtone did not play: ${e.message}")
      return
    }
    ringtone = r
    if (Build.VERSION.SDK_INT < 28) handler.postDelayed(keepLooping, LOOP_CHECK_MS)
  }

  private fun vibrate() {
    val v =
      if (Build.VERSION.SDK_INT >= 31) {
        appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
      } else {
        @Suppress("DEPRECATION")
        appContext.getSystemService(Vibrator::class.java)
      }
    if (v == null || !v.hasVibrator()) return
    // On 1 s, off 1 s, repeating from index 1.
    val pattern = longArrayOf(0, 1_000, 1_000)
    try {
      when {
        Build.VERSION.SDK_INT >= 33 ->
          v.vibrate(
            VibrationEffect.createWaveform(pattern, 1),
            VibrationAttributes.createForUsage(VibrationAttributes.USAGE_RINGTONE),
          )
        Build.VERSION.SDK_INT >= 26 ->
          @Suppress("DEPRECATION") // the AudioAttributes overload is the ringtone-usage API before 33
          v.vibrate(VibrationEffect.createWaveform(pattern, 1), RINGTONE_ATTRIBUTES)
        else ->
          @Suppress("DEPRECATION")
          v.vibrate(pattern, 1, RINGTONE_ATTRIBUTES)
      }
      vibrator = v
    } catch (e: RuntimeException) {
      Log.w(TAG, "Vibration refused: ${e.message}")
    }
  }

  private fun startRingback() {
    val pcm = RINGBACK_PCM
    var track: AudioTrack? = null
    try {
      track =
        AudioTrack.Builder()
          .setAudioAttributes(RINGBACK_ATTRIBUTES)
          .setAudioFormat(
            AudioFormat.Builder()
              .setSampleRate(RINGBACK_RATE)
              .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
              .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
              .build()
          )
          .setTransferMode(AudioTrack.MODE_STATIC)
          .setBufferSizeInBytes(pcm.size * 2)
          .build()
      check(track.write(pcm, 0, pcm.size) == pcm.size) { "short write" }
      check(track.setLoopPoints(0, pcm.size, -1) == AudioTrack.SUCCESS) { "loop points refused" }
      track.play()
      ringback = track
      Log.i(TAG, "Ringback tone playing")
    } catch (e: RuntimeException) {
      // No track to spare, or the audio server refused it: the caller simply hears no ringback.
      Log.w(TAG, "No ringback tone: ${e.message}")
      track?.release()
    }
  }

  private fun stopNow() {
    handler.removeCallbacks(keepLooping)
    ringtone?.let {
      try {
        it.stop()
      } catch (e: RuntimeException) {
        Log.w(TAG, "Ringtone stop failed: ${e.message}")
      }
    }
    ringtone = null
    vibrator?.cancel()
    vibrator = null
    ringback?.let {
      try {
        it.stop()
      } catch (e: IllegalStateException) {
        Log.w(TAG, "Ringback stop failed: ${e.message}")
      }
      it.release()
    }
    ringback = null
    abandonFocus()
  }

  private fun requestFocus() {
    val am = audioManager ?: return
    if (Build.VERSION.SDK_INT >= 26) {
      val request =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
          .setAudioAttributes(RINGTONE_ATTRIBUTES)
          .setOnAudioFocusChangeListener({ Log.d(TAG, "Ringtone focus changed: $it") }, handler)
          .build()
      focusRequest = request
      am.requestAudioFocus(request)
    } else {
      @Suppress("DEPRECATION")
      am.requestAudioFocus(legacyFocusListener, AudioManager.STREAM_RING, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
    }
  }

  private fun abandonFocus() {
    val am = audioManager ?: return
    if (Build.VERSION.SDK_INT >= 26) {
      focusRequest?.let { am.abandonAudioFocusRequest(it) }
      focusRequest = null
    } else {
      @Suppress("DEPRECATION")
      am.abandonAudioFocus(legacyFocusListener)
    }
  }

  private val legacyFocusListener = AudioManager.OnAudioFocusChangeListener { Log.d(TAG, "Ringtone focus changed: $it") }

  private companion object {
    const val TAG = "CoveCall"
    const val LOOP_CHECK_MS = 1_000L
    const val RINGBACK_RATE = 8_000
    val RINGBACK_ATTRIBUTES: AudioAttributes =
      AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /** One 5 s period: 1 s of 425 Hz at about -10 dBFS with 10 ms ramps, then 4 s of silence. */
    val RINGBACK_PCM: ShortArray by lazy {
      val on = RINGBACK_RATE
      val ramp = RINGBACK_RATE / 100
      val pcm = ShortArray(RINGBACK_RATE * 5)
      for (i in 0 until on) {
        val envelope = minOf(1.0, i.toDouble() / ramp, (on - 1 - i).toDouble() / ramp)
        val sample = Math.sin(2 * Math.PI * 425 * i / RINGBACK_RATE) * envelope * 0.3 * Short.MAX_VALUE
        pcm[i] = sample.toInt().toShort()
      }
      pcm
    }
    val RINGTONE_ATTRIBUTES: AudioAttributes =
      AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
  }
}
