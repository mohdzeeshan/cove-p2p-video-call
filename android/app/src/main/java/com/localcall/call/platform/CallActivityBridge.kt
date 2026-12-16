package com.localcall.call.platform

import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Rational
import android.view.WindowManager
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import com.localcall.R
import com.localcall.call.WindowPolicy
import java.lang.ref.WeakReference

/**
 * Process-wide link between the call engine and MainActivity, which Android creates and destroys
 * on its own schedule. The engine sets the [WindowPolicy] derived by the controller; the bridge
 * keeps the latest one and applies it to the activity that exists, now or when it is created:
 * FLAG_KEEP_SCREEN_ON, show-when-locked / turn-screen-on, and the picture-in-picture parameters
 * (auto-enter on API 31+, aspect ratio, source rect hint, mute and end-call actions). It reports
 * picture-in-picture changes and the Accept action of the incoming-call notification back.
 *
 * State is confined to the main thread; entry points from other threads post there.
 */
internal object CallActivityBridge {
  interface Listener {
    fun onPictureInPictureChanged(active: Boolean)

    /** The incoming-call notification's Accept brought the activity to the front. */
    fun onAnswerRequested()
  }

  const val ACTION_SHOW_CALL = "com.localcall.action.SHOW_CALL"
  const val ACTION_ANSWER = "com.localcall.action.ANSWER"

  private const val TAG = "CoveCall"
  private val DEFAULT_ASPECT = Rational(9, 16)
  // Android refuses PiP aspect ratios outside 1:2.39 .. 2.39:1.
  private const val MIN_ASPECT = 1 / 2.39f
  private const val MAX_ASPECT = 2.39f

  private val main = Handler(Looper.getMainLooper())

  @Volatile private var listener: Listener? = null

  // Main thread only.
  private var activity: WeakReference<Activity>? = null
  private var policy = WindowPolicy.NONE
  private var remoteAspect: Rational? = null
  private var pendingAnswer = false
  private var lastParams: String? = null
  private var inPictureInPicture = false

  fun setListener(value: Listener?) {
    listener = value
  }

  /** Clears [value] only if it is still the current listener (a newer engine may have replaced it). */
  fun clearListener(value: Listener) {
    if (listener === value) listener = null
  }

  fun setPolicy(value: WindowPolicy) {
    main.post {
      val previous = policy
      policy = value
      val a = current() ?: return@post
      apply(a)
      // The call ended while the window was in picture-in-picture: close the small window
      // (the room stays, under the session notification) instead of leaving a room screen there.
      if (previous.pictureInPicture && !value.pictureInPicture && inPictureInPicture) {
        Log.i(TAG, "Call ended in picture-in-picture; moving the task to the back")
        a.moveTaskToBack(false)
      }
    }
  }

  fun isSupported(context: Context): Boolean =
    Build.VERSION.SDK_INT >= 26 &&
      context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

  /** [onResult] runs on the main thread with null on success. */
  fun enterPictureInPicture(onResult: (Throwable?) -> Unit) {
    main.post {
      val a = current()
      val error =
        when {
          Build.VERSION.SDK_INT < 26 -> IllegalStateException("Picture-in-picture needs Android 8.0")
          a == null -> IllegalStateException("The app is not open")
          a.isInPictureInPictureMode -> null
          else ->
            try {
              if (a.enterPictureInPictureMode(params(a))) null
              else IllegalStateException("Picture-in-picture was refused (it may be off for this app)")
            } catch (e: IllegalStateException) {
              e
            } catch (e: IllegalArgumentException) {
              e
            }
        }
      onResult(error)
    }
  }

  /** CoveVideoView with the remote track: the frame size (rotation applied). Main thread. */
  @MainThread
  fun onRemoteVideoSize(width: Int, height: Int) {
    if (width <= 0 || height <= 0) return
    val ratio = (width.toFloat() / height).coerceIn(MIN_ASPECT, MAX_ASPECT)
    val aspect = if (ratio == width.toFloat() / height) Rational(width, height) else Rational((ratio * 1000).toInt(), 1000)
    if (aspect == remoteAspect) return
    remoteAspect = aspect
    current()?.let { updatePictureInPictureParams(it) }
  }

  // ---- MainActivity callbacks (main thread) ------------------------------------------------

  @MainThread
  fun onCreate(a: Activity, intent: Intent?) {
    activity = WeakReference(a)
    lastParams = null
    apply(a)
    onIntent(a, intent)
  }

  @MainThread
  fun onIntent(a: Activity, intent: Intent?) {
    if (intent?.action != ACTION_ANSWER) return
    pendingAnswer = true
    // Consumed: a recreated activity must not answer again.
    a.intent = Intent(intent).setAction(ACTION_SHOW_CALL)
  }

  /** After super.onResume(), so the engine has heard "foreground" first. */
  @MainThread
  fun onResume(a: Activity) {
    if (current() !== a) onCreate(a, null)
    if (pendingAnswer) {
      pendingAnswer = false
      listener?.onAnswerRequested()
    }
  }

  /** API 26..30: entering picture-in-picture by hand when the user leaves (31+ auto-enters). */
  @MainThread
  fun onUserLeaveHint(a: Activity) {
    if (Build.VERSION.SDK_INT < 26 || Build.VERSION.SDK_INT >= 31) return
    if (!policy.pictureInPicture || !isSupported(a)) return
    try {
      a.enterPictureInPictureMode(params(a))
    } catch (e: IllegalStateException) {
      Log.w(TAG, "Could not enter picture-in-picture: ${e.message}")
    }
  }

  @MainThread
  fun onPictureInPictureModeChanged(a: Activity, active: Boolean) {
    if (current() !== a) return
    inPictureInPicture = active
    listener?.onPictureInPictureChanged(active)
  }

  @MainThread
  fun onDestroy(a: Activity) {
    if (current() !== a) return
    activity = null
    if (inPictureInPicture) {
      inPictureInPicture = false
      listener?.onPictureInPictureChanged(false)
    }
  }

  // ---- Applying the policy -----------------------------------------------------------------

  private fun current(): Activity? = activity?.get()?.takeUnless { it.isDestroyed }

  private fun apply(a: Activity) {
    val p = policy
    val window = a.window
    if (p.keepScreenOn) {
      window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    } else {
      window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    if (Build.VERSION.SDK_INT >= 27) {
      a.setShowWhenLocked(p.showWhenLocked)
      a.setTurnScreenOn(p.turnScreenOn)
    } else {
      applyLegacyLockScreenFlags(a, p)
    }
    updatePictureInPictureParams(a)
  }

  /** API 24..26: the window flags that setShowWhenLocked/setTurnScreenOn replaced. */
  @Suppress("DEPRECATION")
  private fun applyLegacyLockScreenFlags(a: Activity, p: WindowPolicy) {
    val window = a.window
    val flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED to p.showWhenLocked
    val wake = WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON to p.turnScreenOn
    for ((flag, on) in listOf(flags, wake)) {
      if (on) window.addFlags(flag) else window.clearFlags(flag)
    }
  }

  private fun updatePictureInPictureParams(a: Activity) {
    if (Build.VERSION.SDK_INT < 26 || !isSupported(a)) return
    val p = policy
    val key = "${p.pictureInPicture}/${p.micEnabled}/${aspect()}"
    if (key == lastParams) return
    try {
      a.setPictureInPictureParams(params(a))
      lastParams = key
    } catch (e: RuntimeException) {
      Log.w(TAG, "Could not set picture-in-picture parameters: ${e.message}")
    }
  }

  private fun aspect(): Rational = remoteAspect ?: DEFAULT_ASPECT

  @RequiresApi(26)
  private fun params(a: Activity): PictureInPictureParams {
    val p = policy
    val aspect = aspect()
    val builder =
      PictureInPictureParams.Builder()
        .setAspectRatio(aspect)
        .setActions(if (p.pictureInPicture) actions(a, p.micEnabled) else emptyList())
    sourceRect(a, aspect)?.let { builder.setSourceRectHint(it) }
    // Armed only while a call exists, so Home outside a call does not shrink the app.
    if (Build.VERSION.SDK_INT >= 31) builder.setAutoEnterEnabled(p.pictureInPicture)
    return builder.build()
  }

  /** The centred part of the full-screen remote video that the PiP window will show. */
  private fun sourceRect(a: Activity, aspect: Rational): Rect? {
    val view = a.window?.decorView ?: return null
    val w = view.width
    val h = view.height
    if (w <= 0 || h <= 0) return null
    val ratio = aspect.toFloat()
    val (rw, rh) = if (w.toFloat() / h > ratio) (h * ratio).toInt() to h else w to (w / ratio).toInt()
    val left = (w - rw) / 2
    val top = (h - rh) / 2
    return Rect(left, top, left + rw, top + rh)
  }

  @RequiresApi(26)
  private fun actions(context: Context, micEnabled: Boolean): List<RemoteAction> {
    val mic =
      RemoteAction(
        Icon.createWithResource(context, if (micEnabled) R.drawable.ic_pip_mic_off else R.drawable.ic_pip_mic),
        context.getString(if (micEnabled) R.string.pip_action_mute else R.string.pip_action_unmute),
        context.getString(if (micEnabled) R.string.pip_action_mute else R.string.pip_action_unmute),
        CallActionReceiver.pendingIntent(context, CallActionReceiver.ACTION_TOGGLE_MIC),
      )
    val end =
      RemoteAction(
        Icon.createWithResource(context, R.drawable.ic_pip_call_end),
        context.getString(R.string.notification_action_end_call),
        context.getString(R.string.notification_action_end_call),
        CallActionReceiver.pendingIntent(context, CallActionReceiver.ACTION_END_CALL),
      )
    return listOf(mic, end)
  }

  /** For notifications: opens (or brings forward) MainActivity on the call or incoming screen. */
  fun activityIntent(context: Context, action: String, requestCode: Int): PendingIntent =
    PendingIntent.getActivity(
      context,
      requestCode,
      Intent(context, com.localcall.MainActivity::class.java)
        .setAction(action)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
