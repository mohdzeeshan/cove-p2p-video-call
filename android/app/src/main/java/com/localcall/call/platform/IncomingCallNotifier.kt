package com.localcall.call.platform

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import com.localcall.R

/**
 * The incoming-call notification, posted by the controller only while the host rings and the app
 * is not in the foreground (in the foreground the in-app incoming screen shows instead).
 *
 * A call-style notification (`CallStyle.forIncomingCall`, category CALL) on its own
 * high-importance channel, with Decline (a broadcast that rejects directly) and Accept (opens
 * MainActivity, which accepts once it is resumed, so the camera and microphone service types are
 * added while the app is visible). Tapping it opens the incoming screen.
 *
 * Full-screen intent: always set. On a locked or sleeping phone it launches the activity over the
 * lock screen (the window policy turns the screen on and shows when locked). Since Android 14
 * USE_FULL_SCREEN_INTENT is special app access that Play only grants by default to calling and
 * alarm apps; without it the system strips the full-screen intent (marking the notification as
 * having asked for one) and shows a heads-up notification instead. Android only posts a
 * call-style notification that has a full-screen intent or belongs to a foreground service, and
 * a stripped one still counts as having asked, so the notification posts either way.
 *
 * The channel has no sound or vibration: [com.localcall.localpeer.CallRinger] rings by itself,
 * in the foreground too, following the ringer mode.
 */
internal class IncomingCallNotifier(context: Context) {
  private val appContext = context.applicationContext
  private val manager = NotificationManagerCompat.from(appContext)

  @SuppressLint("MissingPermission") // POST_NOTIFICATIONS is checked in canPost()
  fun show(callerName: String) {
    if (!canPost()) {
      Log.w(TAG, "Incoming call from $callerName, but notifications are not allowed; ringing only")
      return
    }
    ensureChannel()
    if (Build.VERSION.SDK_INT >= 34) {
      val fullScreen = appContext.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
      Log.i(TAG, "Incoming-call notification (full-screen intent ${if (fullScreen) "allowed" else "not allowed: heads-up only"})")
    }
    val caller = Person.Builder().setName(callerName.ifBlank { "Cove" }).setImportant(true).build()
    val open = CallActivityBridge.activityIntent(appContext, CallActivityBridge.ACTION_SHOW_CALL, REQUEST_OPEN)
    val answer = CallActivityBridge.activityIntent(appContext, CallActivityBridge.ACTION_ANSWER, REQUEST_ANSWER)
    val decline = CallActionReceiver.pendingIntent(appContext, CallActionReceiver.ACTION_DECLINE)
    val notification =
      NotificationCompat.Builder(appContext, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat_call)
        .setColor(0xFFFFB454.toInt())
        .setContentTitle(callerName)
        .setContentText(appContext.getString(R.string.incoming_call_text))
        .setCategory(NotificationCompat.CATEGORY_CALL)
        .setPriority(NotificationCompat.PRIORITY_MAX)
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .setOngoing(true)
        .setAutoCancel(false)
        .setContentIntent(open)
        .setFullScreenIntent(open, true)
        // The ring times out after 45 s; this also clears a notification left by a dead process.
        .setTimeoutAfter(RING_TIMEOUT_MS)
        .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, decline, answer).setIsVideo(true))
        .build()
    try {
      manager.notify(NOTIFICATION_ID, notification)
    } catch (e: RuntimeException) {
      Log.w(TAG, "Could not post the incoming-call notification: ${e.message}")
    }
  }

  fun clear() {
    manager.cancel(NOTIFICATION_ID)
  }

  private fun canPost(): Boolean {
    val granted =
      Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    return granted && manager.areNotificationsEnabled()
  }

  private fun ensureChannel() {
    manager.createNotificationChannel(
      NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
        .setName(appContext.getString(R.string.incoming_call_channel))
        .setSound(null, null)
        .setVibrationEnabled(false)
        .setShowBadge(false)
        .build()
    )
  }

  private companion object {
    const val TAG = "CoveCall"
    const val CHANNEL_ID = "incoming_call"
    const val NOTIFICATION_ID = 0x10CA2
    const val REQUEST_OPEN = 1
    const val REQUEST_ANSWER = 2
    const val RING_TIMEOUT_MS = 50_000L
  }
}
