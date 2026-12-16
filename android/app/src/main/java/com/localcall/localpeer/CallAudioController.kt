package com.localcall.localpeer

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.localcall.call.AudioFocusChange
import com.localcall.call.AudioRoute
import java.util.concurrent.Executor

/**
 * Call audio: communication mode, audio focus, and the output route (speaker, earpiece, wired or
 * Bluetooth headset). Mode, focus and route are held only while a call exists; the output devices
 * are watched for the life of the engine so the UI can offer routes before a call, too.
 *
 * Routing: API 31+ uses `setCommunicationDevice` with a device from
 * `getAvailableCommunicationDevices` (no runtime permission is involved; the SDK annotates
 * neither with one, and the contract exposes only the kind of route, not device names, so
 * BLUETOOTH_CONNECT is not needed). Below 31 it uses the speakerphone switch, the system's own
 * routing to a wired headset, and `startBluetoothSco` for a Bluetooth headset, watching the SCO
 * state broadcast.
 *
 * Thread-safe via [lock]. AudioManager is called while holding it; that is safe because none of
 * the callbacks we register (focus, device changes, SCO state) take the lock on the system's
 * thread: they hop to [executor] first. [onFocusChange] and [onRoutesChanged] run on [executor].
 */
internal class CallAudioController(
  context: Context,
  private val executor: Executor,
  private val onFocusChange: (AudioFocusChange) -> Unit,
  private val onRoutesChanged: (Set<AudioRoute>) -> Unit,
) {
  private val appContext = context.applicationContext
  private val audioManager: AudioManager? = appContext.getSystemService(AudioManager::class.java)
  private val main = Handler(Looper.getMainLooper())
  private val lock = Any()

  // Guarded by lock.
  private var active = false
  private var route = AudioRoute.SPEAKER
  private var savedMode = AudioManager.MODE_NORMAL
  private var savedSpeakerphone = false
  private var focusRequest: AudioFocusRequest? = null
  private var monitoring = false
  private var lastReported: Set<AudioRoute>? = null
  /** Below 31: we started Bluetooth SCO for the current route. */
  private var scoStarted = false
  /** Below 31: SCO failed or dropped for the connected headset; not offered until headsets change. */
  private var scoUnusable = false

  private val focusListener =
    AudioManager.OnAudioFocusChangeListener { change ->
      Log.d(TAG, "Audio focus changed: $change")
      val mapped =
        when (change) {
          AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> AudioFocusChange.LOSS_TRANSIENT
          AudioManager.AUDIOFOCUS_LOSS -> AudioFocusChange.LOSS
          AudioManager.AUDIOFOCUS_GAIN -> AudioFocusChange.GAIN
          // CAN_DUCK (a notification sound): a call keeps talking through it.
          else -> null
        }
      if (mapped != null) {
        executor.execute {
          if (mapped == AudioFocusChange.GAIN) reassert()
          onFocusChange(mapped)
        }
      }
    }

  private val deviceCallback =
    object : AudioDeviceCallback() {
      override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) =
        devicesChanged(addedDevices)

      override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) =
        devicesChanged(removedDevices)
    }

  private val scoReceiver =
    object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) {
        val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)
        executor.execute { onScoState(state) }
      }
    }

  /** Starts watching output devices; reports the current set at once. Idempotent. */
  fun startMonitoring() {
    val am = audioManager ?: return
    synchronized(lock) {
      if (monitoring) return
      monitoring = true
    }
    // Delivered on the main thread; the callback only hops to the executor.
    am.registerAudioDeviceCallback(deviceCallback, main)
    if (Build.VERSION.SDK_INT < 31) {
      ContextCompat.registerReceiver(
        appContext,
        scoReceiver,
        IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
        ContextCompat.RECEIVER_NOT_EXPORTED, // a system broadcast still reaches it
      )
    }
    executor.execute { refresh() }
  }

  /** Call audio on (with [route]) or off. @return whether audio focus was granted (the mode is set either way). */
  fun setInCall(enabled: Boolean, route: AudioRoute? = null): Boolean {
    val am = audioManager ?: return true
    return synchronized(lock) {
      if (route != null) this.route = route
      if (enabled) enable(am) else disable(am).let { true }
    }
  }

  fun setRoute(route: AudioRoute) {
    val am = audioManager ?: return
    synchronized(lock) {
      this.route = route
      if (active) applyRoute(am)
    }
  }

  /** After a permanent focus loss: asks for focus again. @return whether it was granted. */
  fun requestFocusAgain(): Boolean {
    val am = audioManager ?: return true
    return synchronized(lock) {
      if (!active) return@synchronized false
      val granted = requestFocus(am)
      if (granted) reassertLocked(am)
      granted
    }
  }

  /** Something (a phone call, the system's idle-mode reset) may have changed the mode and route; put ours back. */
  fun reassert() {
    val am = audioManager ?: return
    synchronized(lock) { if (active) reassertLocked(am) }
  }

  fun release() {
    setInCall(false)
    val am = audioManager ?: return
    synchronized(lock) {
      if (!monitoring) return
      monitoring = false
    }
    am.unregisterAudioDeviceCallback(deviceCallback)
    if (Build.VERSION.SDK_INT < 31) {
      try {
        appContext.unregisterReceiver(scoReceiver)
      } catch (e: IllegalArgumentException) {
        Log.d(TAG, "SCO receiver was not registered")
      }
    }
  }

  private fun reassertLocked(am: AudioManager) {
    if (am.mode != AudioManager.MODE_IN_COMMUNICATION) am.mode = AudioManager.MODE_IN_COMMUNICATION
    applyRoute(am)
  }

  private fun enable(am: AudioManager): Boolean {
    if (active) return true // idempotent: a second enable must not overwrite the saved mode
    savedMode = am.mode
    @Suppress("DEPRECATION") // still the pre-31 speaker API, and its state is ours to restore
    savedSpeakerphone = am.isSpeakerphoneOn
    val granted = requestFocus(am)
    am.mode = AudioManager.MODE_IN_COMMUNICATION
    active = true
    applyRoute(am)
    return granted
  }

  private fun disable(am: AudioManager) {
    if (!active) return
    active = false
    if (Build.VERSION.SDK_INT >= 31) {
      am.clearCommunicationDevice()
    } else {
      stopScoLocked(am)
      @Suppress("DEPRECATION")
      am.isSpeakerphoneOn = savedSpeakerphone
    }
    // A "previous" MODE_IN_COMMUNICATION can only be a leftover (e.g. from a crashed session);
    // restoring it would keep the device in call mode after the call.
    am.mode =
      if (savedMode == AudioManager.MODE_IN_COMMUNICATION) AudioManager.MODE_NORMAL else savedMode
    abandonFocus(am)
  }

  private fun applyRoute(am: AudioManager) {
    if (Build.VERSION.SDK_INT >= 31) {
      val devices = am.availableCommunicationDevices
      val target = typesFor(route).firstNotNullOfOrNull { type -> devices.firstOrNull { it.type == type } }
      when {
        target == null -> {
          Log.w(TAG, "No communication device for ${route.wire}; using the system default")
          am.clearCommunicationDevice()
        }
        am.communicationDevice?.id == target.id -> Unit
        !am.setCommunicationDevice(target) -> {
          Log.w(TAG, "setCommunicationDevice(${route.wire}) refused; using the system default")
          am.clearCommunicationDevice()
        }
      }
    } else {
      applyLegacyRoute(am)
    }
  }

  /** Below 31: the deprecated speakerphone and SCO switches are the only routing API. */
  @Suppress("DEPRECATION")
  private fun applyLegacyRoute(am: AudioManager) {
    if (route == AudioRoute.BLUETOOTH) {
      am.isSpeakerphoneOn = false
      if (!scoStarted) {
        scoStarted = true
        am.startBluetoothSco() // asynchronous; the SCO state broadcast reports the outcome
      }
      am.isBluetoothScoOn = true
    } else {
      stopScoLocked(am)
      // Speaker off: the system plays to a wired headset if one is plugged in, else the earpiece.
      am.isSpeakerphoneOn = route == AudioRoute.SPEAKER
    }
  }

  @Suppress("DEPRECATION")
  private fun stopScoLocked(am: AudioManager) {
    if (!scoStarted) return
    scoStarted = false
    am.isBluetoothScoOn = false
    am.stopBluetoothSco()
  }

  /** Output kinds present now. On API 31+ only devices usable for communication count. */
  private fun presentRoutes(am: AudioManager): Set<AudioRoute> {
    val types =
      if (Build.VERSION.SDK_INT >= 31) {
        am.availableCommunicationDevices.map { it.type }
      } else {
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
      }
    return buildSet {
      if (AudioDeviceInfo.TYPE_BUILTIN_SPEAKER in types) add(AudioRoute.SPEAKER)
      if (AudioDeviceInfo.TYPE_BUILTIN_EARPIECE in types) add(AudioRoute.EARPIECE)
      if (types.any { it in WIRED_TYPES }) add(AudioRoute.WIRED)
      if (types.any { it in bluetoothTypes() } && !scoUnusable) add(AudioRoute.BLUETOOTH)
    }
  }

  private fun devicesChanged(devices: Array<out AudioDeviceInfo>?) {
    val headsetChanged = devices.orEmpty().any { it.type in bluetoothTypes() }
    executor.execute {
      if (headsetChanged) synchronized(lock) { scoUnusable = false }
      refresh()
    }
  }

  /** Executor thread: re-applies the route to the current device objects and reports the kinds. */
  private fun refresh() {
    val am = audioManager ?: return
    val present =
      synchronized(lock) {
        // Same kind, new device (another headset), or the chosen device just went away (the
        // controller follows with a new route).
        if (active) applyRoute(am)
        presentRoutes(am).takeIf { it != lastReported }?.also { lastReported = it }
      }
    if (present != null) {
      Log.i(TAG, "Audio routes present: ${present.joinToString { it.wire }}")
      onRoutesChanged(present)
    }
  }

  /** Below 31 only. */
  private fun onScoState(state: Int) {
    val am = audioManager ?: return
    synchronized(lock) {
      Log.i(TAG, "Bluetooth SCO state $state (started=$scoStarted)")
      if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED && scoStarted && active && route == AudioRoute.BLUETOOTH) {
        // The link did not come up, or the headset dropped it: stop offering Bluetooth until
        // the headsets change, so the controller falls back instead of retrying in a loop.
        stopScoLocked(am)
        scoUnusable = true
      }
    }
    refresh()
  }

  private fun requestFocus(am: AudioManager): Boolean {
    val result =
      if (Build.VERSION.SDK_INT >= 26) {
        val request =
          focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
              AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        focusRequest = request
        am.requestAudioFocus(request)
      } else {
        @Suppress("DEPRECATION")
        am.requestAudioFocus(focusListener, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN)
      }
    if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
      Log.w(TAG, "Audio focus not granted (result $result)")
    }
    return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
  }

  private fun abandonFocus(am: AudioManager) {
    if (Build.VERSION.SDK_INT >= 26) {
      focusRequest?.let { am.abandonAudioFocusRequest(it) }
      focusRequest = null
    } else {
      @Suppress("DEPRECATION")
      am.abandonAudioFocus(focusListener)
    }
  }

  private companion object {
    const val TAG = "CoveCall"

    @SuppressLint("InlinedApi") // a constant; only compared with device types the system reports
    val WIRED_TYPES =
      setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
      )

    /** Priority order within a kind (API 31+ resolves a route to the first present). */
    @SuppressLint("InlinedApi") // constants; only compared with device types the system reports
    fun typesFor(route: AudioRoute): List<Int> =
      when (route) {
        AudioRoute.SPEAKER -> listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        AudioRoute.EARPIECE -> listOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        AudioRoute.WIRED ->
          listOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
          )
        AudioRoute.BLUETOOTH ->
          listOf(
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
          )
      }

    /** Below 31 only SCO can carry call audio from this app. */
    fun bluetoothTypes(): List<Int> =
      if (Build.VERSION.SDK_INT >= 31) typesFor(AudioRoute.BLUETOOTH) else listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
  }
}
