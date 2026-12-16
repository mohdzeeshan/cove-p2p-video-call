package com.localcall.call.webrtc

import android.util.Log
import org.webrtc.VideoSink
import org.webrtc.VideoTrack

/**
 * Connects video views to the call's current local and remote tracks, whichever comes first:
 * a view may mount before the track exists (it is attached when the track appears) or after.
 *
 * Two threads meet here: views register on the main thread, the media thread sets and clears
 * tracks. One lock covers both, and the media thread always clears a track here before it
 * disposes it, so a view can never call addSink/removeSink on a disposed track. After
 * [unregister] returns, the sink receives no more frames.
 *
 * [Binding.onChanged] runs outside the lock on whichever thread made the change; views re-read
 * [hasTrack] on their own thread, so the order of notifications does not matter.
 */
internal class VideoSinkRegistry {
  enum class Source {
    LOCAL,
    REMOTE,
  }

  class Binding(val sink: VideoSink, val onChanged: () -> Unit)

  private val lock = Any()
  private val tracks = HashMap<Source, VideoTrack>()
  private val bindings = HashMap<Source, LinkedHashSet<Binding>>()

  /** Media thread. Moves every bound view from the previous track (if any) to [track]. */
  fun setTrack(source: Source, track: VideoTrack?) {
    val notify: List<Binding>
    synchronized(lock) {
      val previous = tracks[source]
      if (previous === track) return
      val bound = bindings[source].orEmpty()
      if (previous != null) bound.forEach { removeQuietly(previous, it.sink) }
      if (track == null) tracks.remove(source) else tracks[source] = track
      if (track != null) bound.forEach { track.addSink(it.sink) }
      notify = bound.toList()
    }
    notify.forEach { it.onChanged() }
  }

  fun hasTrack(source: Source): Boolean = synchronized(lock) { tracks[source] != null }

  /** Main thread. */
  fun register(source: Source, binding: Binding) {
    synchronized(lock) {
      if (!bindings.getOrPut(source) { LinkedHashSet() }.add(binding)) return
      tracks[source]?.addSink(binding.sink)
    }
    binding.onChanged()
  }

  /** Main thread. Idempotent. */
  fun unregister(source: Source, binding: Binding) {
    synchronized(lock) {
      if (bindings[source]?.remove(binding) != true) return
      tracks[source]?.let { removeQuietly(it, binding.sink) }
    }
  }

  private fun removeQuietly(track: VideoTrack, sink: VideoSink) {
    try {
      track.removeSink(sink)
    } catch (e: IllegalStateException) {
      // Cannot happen while the dispose order above is kept; never crash the UI over it.
      Log.w(TAG, "removeSink on a disposed track", e)
    }
  }
}
