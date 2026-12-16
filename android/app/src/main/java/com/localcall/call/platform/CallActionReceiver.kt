package com.localcall.call.platform

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Buttons that act without opening the app: Decline on the incoming-call notification, Stop /
 * Leave / End call on the session notification, and mute / end call in the picture-in-picture
 * window. Not exported; only our own PendingIntents reach it. Accept is not here: it must open
 * the activity (Android 12+ forbids starting an activity from a receiver behind a notification,
 * and the camera/microphone service types need the app visible).
 */
class CallActionReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val action = intent.action.orEmpty()
    val engine = CoveCallEngine.active
    if (engine == null) {
      Log.w(TAG, "Notification action $action, but the call engine is gone")
      return
    }
    Log.i(TAG, "Notification action: $action")
    engine.onUserAction(action)
  }

  internal companion object {
    private const val TAG = "CoveCall"
    const val ACTION_DECLINE = "com.localcall.action.DECLINE"
    const val ACTION_END_CALL = "com.localcall.action.END_CALL"
    const val ACTION_STOP_SESSION = "com.localcall.action.STOP_SESSION"
    const val ACTION_TOGGLE_MIC = "com.localcall.action.TOGGLE_MIC"

    private val REQUEST_CODES =
      mapOf(ACTION_DECLINE to 11, ACTION_END_CALL to 12, ACTION_STOP_SESSION to 13, ACTION_TOGGLE_MIC to 14)

    fun pendingIntent(context: Context, action: String): PendingIntent =
      PendingIntent.getBroadcast(
        context,
        REQUEST_CODES.getValue(action),
        Intent(context, CallActionReceiver::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
  }
}
