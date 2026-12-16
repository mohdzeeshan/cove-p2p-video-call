package com.localcall.call

/**
 * Audio route rules for a video call (see `audioRoute` / `setAudioRoute` in NativeCoveCall.ts).
 * Pure: the device adapter reports which kinds of output exist, the controller keeps the user's
 * choice, and these functions decide what is offered and what plays.
 */
internal object AudioRoutes {
  /**
   * The routes the user can pick, in display order. The loudspeaker is always offered (it is the
   * fallback of every rule). The earpiece is hidden while a wired headset is plugged in, as the
   * contract says; Android itself would play to the headset anyway.
   */
  fun available(present: Set<AudioRoute>): List<AudioRoute> =
    AudioRoute.entries.filter { route ->
      when (route) {
        AudioRoute.SPEAKER -> true
        AudioRoute.EARPIECE -> route in present && AudioRoute.WIRED !in present
        else -> route in present
      }
    }

  /** No choice, or the chosen device went away: bluetooth > wired > speaker (a video call). */
  fun default(available: List<AudioRoute>): AudioRoute =
    when {
      AudioRoute.BLUETOOTH in available -> AudioRoute.BLUETOOTH
      AudioRoute.WIRED in available -> AudioRoute.WIRED
      else -> AudioRoute.SPEAKER
    }

  /** `setSpeakerOn(false)`: a headset if one is connected, else the earpiece. */
  fun personal(available: List<AudioRoute>): AudioRoute =
    listOf(AudioRoute.BLUETOOTH, AudioRoute.WIRED, AudioRoute.EARPIECE).firstOrNull { it in available }
      ?: AudioRoute.SPEAKER

  fun effective(available: List<AudioRoute>, choice: AudioRoute?): AudioRoute =
    choice?.takeIf { it in available } ?: default(available)
}
