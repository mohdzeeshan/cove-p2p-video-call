package com.localcall

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import com.facebook.react.ReactActivity
import com.facebook.react.ReactActivityDelegate
import com.facebook.react.defaults.DefaultReactActivityDelegate
import com.localcall.call.platform.CallActivityBridge

/**
 * The React Native activity. Call-related window behaviour (keep-screen-on, lock screen,
 * picture-in-picture) is decided by the call engine; this class forwards lifecycle events to
 * [CallActivityBridge], always after the ReactActivity implementation has run, and keeps React
 * rendering inside the picture-in-picture window.
 */
class MainActivity : ReactActivity() {
  /**
   * In picture-in-picture the activity is paused but visible. React Native stops mounting UI
   * updates while its host is paused (FabricUIManager.onHostPause), so the small window would
   * keep a frozen frame of the call screen. While the window is shown in picture-in-picture,
   * React is told it is resumed again; onStop (window dismissed or hidden) pauses it for real.
   */
  private var reactResumedInPip = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(null)
    CallActivityBridge.onCreate(this, intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    CallActivityBridge.onIntent(this, intent)
  }

  override fun onResume() {
    reactResumedInPip = false
    super.onResume() // React reports the foreground to the engine first
    CallActivityBridge.onResume(this) // then a pending Accept from the notification runs
  }

  override fun onPause() {
    super.onPause()
    if (isInPictureInPictureMode) keepReactRunningInPip()
  }

  override fun onStop() {
    if (reactResumedInPip) {
      reactResumedInPip = false
      reactActivityDelegate.onPause()
    }
    super.onStop()
  }

  override fun onUserLeaveHint() {
    super.onUserLeaveHint()
    CallActivityBridge.onUserLeaveHint(this)
  }

  override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
    super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
    // Entering may be reported before or after onPause, depending on how it was entered.
    if (isInPictureInPictureMode && !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
      keepReactRunningInPip()
    }
    CallActivityBridge.onPictureInPictureModeChanged(this, isInPictureInPictureMode)
  }

  override fun onDestroy() {
    CallActivityBridge.onDestroy(this)
    super.onDestroy()
  }

  private fun keepReactRunningInPip() {
    if (reactResumedInPip) return
    reactResumedInPip = true
    reactActivityDelegate.onResume()
  }

  /**
   * Returns the name of the main component registered from JavaScript. This is used to schedule
   * rendering of the component.
   */
  override fun getMainComponentName(): String = "LocalCall"

  /**
   * Returns the instance of the [ReactActivityDelegate].
   */
  override fun createReactActivityDelegate(): ReactActivityDelegate =
      DefaultReactActivityDelegate(this, mainComponentName)
}
