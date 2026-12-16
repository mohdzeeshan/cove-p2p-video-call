package com.localcall.call.view

import com.facebook.react.module.annotations.ReactModule
import com.facebook.react.uimanager.SimpleViewManager
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.ViewManagerDelegate
import com.facebook.react.uimanager.annotations.ReactProp
import com.facebook.react.viewmanagers.CoveVideoViewManagerDelegate
import com.facebook.react.viewmanagers.CoveVideoViewManagerInterface
import com.localcall.call.webrtc.VideoSinkRegistry

/** Fabric view manager of `CoveVideoView` (src/specs/CoveVideoViewNativeComponent.ts). */
@ReactModule(name = CoveVideoViewManager.NAME)
internal class CoveVideoViewManager :
  SimpleViewManager<CoveVideoView>(), CoveVideoViewManagerInterface<CoveVideoView> {
  private val delegate = CoveVideoViewManagerDelegate(this)

  override fun getDelegate(): ViewManagerDelegate<CoveVideoView> = delegate

  override fun getName(): String = NAME

  override fun createViewInstance(reactContext: ThemedReactContext): CoveVideoView = CoveVideoView(reactContext)

  // Null means the prop was removed: back to the spec's default.

  @ReactProp(name = "source")
  override fun setSource(view: CoveVideoView, value: String?) =
    view.setSource(if (value == "local") VideoSinkRegistry.Source.LOCAL else VideoSinkRegistry.Source.REMOTE)

  @ReactProp(name = "mirror")
  override fun setMirror(view: CoveVideoView, value: Boolean) = view.setMirror(value)

  @ReactProp(name = "objectFit")
  override fun setObjectFit(view: CoveVideoView, value: String?) = view.setContain(value == "contain")

  @ReactProp(name = "overlay")
  override fun setOverlay(view: CoveVideoView, value: Boolean) = view.setOverlay(value)

  override fun onDropViewInstance(view: CoveVideoView) {
    view.drop()
    super.onDropViewInstance(view)
  }

  companion object {
    const val NAME = "CoveVideoView"
  }
}
