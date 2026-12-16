package com.localcall.call.view

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import androidx.core.view.isVisible
import com.localcall.call.platform.CallActivityBridge
import com.localcall.call.webrtc.VideoSinkRegistry
import com.localcall.call.webrtc.WebRtcRuntime
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

/**
 * Renders the call's local or remote video track (see CoveVideoViewNativeComponent.ts).
 *
 * A container around a [SurfaceViewRenderer] rather than the renderer itself, because React
 * Native lays views out with exact sizes, and an exactly sized SurfaceViewRenderer always crops
 * (its scaling type only affects wrap-content measuring). For 'contain' this container sizes and
 * centres the renderer to the frame's aspect ratio instead.
 *
 * Lifecycle: the renderer is initialised on attach and released on detach (and when React Native
 * drops the view), and it is detached from the track before it is released, so a released renderer
 * never receives frames. A view that is attached again (recreated screen) initialises again.
 * The renderer stays GONE while no track is attached: an empty SurfaceView is an opaque hole, not
 * a transparent view.
 */
internal class CoveVideoView(context: Context) : ViewGroup(context) {
  private val main = Handler(Looper.getMainLooper())
  private val renderer = SurfaceViewRenderer(context).apply { visibility = GONE }
  private var initialized = false
  private var dropped = false

  private var source = VideoSinkRegistry.Source.REMOTE
  private var registeredSource: VideoSinkRegistry.Source? = null
  private var contain = false
  private var overlay = false

  /** The current frame size, rotation applied; 0 until the first frame. */
  private var frameWidth = 0
  private var frameHeight = 0

  private val binding = VideoSinkRegistry.Binding(renderer) { main.post(::syncWithTrack) }

  private val events =
    object : RendererCommon.RendererEvents {
      override fun onFirstFrameRendered() = Unit

      // Render thread.
      override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
        val rotated = rotation % 180 != 0
        val width = if (rotated) videoHeight else videoWidth
        val height = if (rotated) videoWidth else videoHeight
        main.post {
          if (width == frameWidth && height == frameHeight) return@post
          frameWidth = width
          frameHeight = height
          if (contain) layoutRenderer()
          // The picture-in-picture window takes the remote video's shape.
          if (source == VideoSinkRegistry.Source.REMOTE) CallActivityBridge.onRemoteVideoSize(width, height)
        }
      }
    }

  init {
    addView(renderer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
  }

  // ---- Props (main thread) -----------------------------------------------------------------

  fun setSource(value: VideoSinkRegistry.Source) {
    if (value == source) return
    source = value
    if (initialized) {
      unbind()
      bind()
    }
  }

  fun setMirror(value: Boolean) = renderer.setMirror(value)

  fun setContain(value: Boolean) {
    if (value == contain) return
    contain = value
    renderer.setScalingType(
      if (value) RendererCommon.ScalingType.SCALE_ASPECT_FIT else RendererCommon.ScalingType.SCALE_ASPECT_FILL
    )
    layoutRenderer()
  }

  fun setOverlay(value: Boolean) {
    if (value == overlay) return
    overlay = value
    renderer.setZOrderMediaOverlay(value)
    // The z-order is read when the surface is created; recreate it if it already exists.
    if (renderer.isVisible) {
      renderer.isVisible = false
      renderer.isVisible = true
    }
  }

  /** React Native dropped the view for good. */
  fun drop() {
    dropped = true
    release()
  }

  // ---- Lifecycle ---------------------------------------------------------------------------

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    if (dropped || initialized) return
    try {
      renderer.init(WebRtcRuntime.eglContext(context), events)
    } catch (e: RuntimeException) {
      Log.e(TAG, "Could not initialise the video renderer", e)
      return
    } catch (e: LinkageError) { // libwebrtc could not load: show nothing rather than crash
      Log.e(TAG, "Could not initialise the video renderer", e)
      return
    }
    renderer.setEnableHardwareScaler(true)
    initialized = true
    bind()
  }

  override fun onDetachedFromWindow() {
    release()
    super.onDetachedFromWindow()
  }

  private fun release() {
    main.removeCallbacksAndMessages(null)
    layoutPosted = false
    if (!initialized) return
    initialized = false
    unbind() // no frames reach the renderer after this
    renderer.visibility = GONE
    renderer.release()
    frameWidth = 0
    frameHeight = 0
  }

  private fun bind() {
    registeredSource = source
    WebRtcRuntime.sinks.register(source, binding)
  }

  private fun unbind() {
    val registered = registeredSource ?: return
    registeredSource = null
    WebRtcRuntime.sinks.unregister(registered, binding)
  }

  /** Main thread: show the renderer while our source has a track. */
  private fun syncWithTrack() {
    val attached = initialized && registeredSource != null && WebRtcRuntime.sinks.hasTrack(source)
    val target = if (attached) VISIBLE else GONE
    if (renderer.visibility == target) return
    if (!attached) {
      renderer.clearImage() // the next track must not start with this one's last frame
      frameWidth = 0
      frameHeight = 0
    }
    renderer.visibility = target
    layoutRenderer()
  }

  // ---- Layout ------------------------------------------------------------------------------

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
  }

  override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) = layoutRenderer()

  private var layoutPosted = false
  private val postedLayout = Runnable {
    layoutPosted = false
    layoutRenderer()
  }

  // React Native does not run Android layout passes for views it manages, so a child's
  // requestLayout() (e.g. the renderer's after a resolution change) would never be honoured.
  override fun requestLayout() {
    super.requestLayout()
    @Suppress("SENSELESS_COMPARISON") // also called from View's constructor, before our fields exist
    if (main == null || postedLayout == null || layoutPosted) return
    layoutPosted = main.post(postedLayout)
  }

  private fun layoutRenderer() {
    val width = width
    val height = height
    if (width == 0 || height == 0) return
    var childWidth = width
    var childHeight = height
    if (contain && frameWidth > 0 && frameHeight > 0) {
      // Largest rectangle with the frame's aspect ratio that fits.
      if (frameWidth.toLong() * height > frameHeight.toLong() * width) {
        childHeight = (width.toLong() * frameHeight / frameWidth).toInt().coerceAtLeast(1)
      } else {
        childWidth = (height.toLong() * frameWidth / frameHeight).toInt().coerceAtLeast(1)
      }
    }
    val left = (width - childWidth) / 2
    val top = (height - childHeight) / 2
    renderer.measure(
      MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
      MeasureSpec.makeMeasureSpec(childHeight, MeasureSpec.EXACTLY),
    )
    renderer.layout(left, top, left + childWidth, top + childHeight)
  }

  private companion object {
    const val TAG = "CoveCall"
  }
}
