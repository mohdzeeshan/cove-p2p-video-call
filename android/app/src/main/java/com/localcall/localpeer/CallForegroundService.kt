package com.localcall.localpeer

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.localcall.R
import com.localcall.call.ServiceAction
import com.localcall.call.ServiceSpec
import com.localcall.call.platform.CallActionReceiver

/**
 * The session foreground service. It runs while a room exists (hosting, joined, ringing, calls,
 * reconnecting), so a host in the background keeps its server socket and NSD advertisement and
 * can ring, and a joined client keeps its connection.
 *
 * Types: `connectedDevice` for the whole session (the app holds a network connection to another
 * device and waits for it), plus `camera|microphone` only while a call captures. Those two need
 * the app in the foreground when they are added (while-in-use permissions; a SecurityException
 * otherwise on Android 14+); the controller adds them when a call starts, which always happens
 * from the visible activity, and retries on the next foreground if they were refused. Calling
 * startForeground again with other types changes the types of the running service.
 *
 * Started with plain startService() rather than startForegroundService(): the latter obliges us
 * to call startForeground() within seconds or the app is crashed, and stopping the service after
 * a refused promotion would trigger that crash too. Promotion happens in [onStartCommand]; its
 * outcome goes back to the caller through [CallServiceBridge]. A refused change leaves a running
 * service as it was.
 */
class CallForegroundService : Service() {
  private var inForeground = false
  private val handler = Handler(Looper.getMainLooper())
  private val stopAfterTaskRemoved = Runnable { stopSelf() }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action != ACTION_START) {
      // Not from CallServiceController (we never ask to be restarted, so this is unexpected).
      if (!inForeground) stopSelf(startId)
      return START_NOT_STICKY
    }
    val requestId = intent.getIntExtra(EXTRA_REQUEST_ID, 0)
    val error =
      try {
        promote(specOf(intent))
        null
      } catch (e: RuntimeException) {
        // ForegroundServiceStartNotAllowedException (app in the background, service not yet in
        // the foreground), SecurityException (camera/microphone types while in the background, or
        // a permission missing), InvalidForegroundServiceTypeException and friends. Never let
        // these crash the app.
        Log.w(TAG, "Could not promote the session service to the foreground", e)
        e
      }
    // stopSelf with startId is a no-op if a newer start is already queued.
    if (error != null && !inForeground) stopSelf(startId)
    CallServiceBridge.complete(requestId, error)
    return START_NOT_STICKY
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    // The app was swiped away from recents. There is no UI left to leave the room or end the
    // call from, so end the session natively (the peer gets leave / call-end) and remove the
    // notification instead of leaving a dead room behind.
    //
    // The service must stay in the foreground until the engine has done that: when a task is
    // removed, the system kills its process unless it runs a foreground service, and calling
    // stopSelf() here got the process killed (emulator, API 35) before `leave` was sent. The
    // engine stops this service itself once the session is idle; the timeout only covers an
    // engine that never answers.
    Log.i(TAG, "Task removed during a session; shutting down")
    if (!CallServiceBridge.notifyTaskRemoved()) {
      stopSelf()
      return
    }
    handler.postDelayed(stopAfterTaskRemoved, TASK_REMOVED_STOP_TIMEOUT_MS)
  }

  override fun onDestroy() {
    handler.removeCallbacks(stopAfterTaskRemoved)
    if (inForeground) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    inForeground = false
    super.onDestroy()
  }

  private fun promote(spec: ServiceSpec) {
    // Same notification id every time, so a repeated start just updates the notification.
    ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(this, spec), typesFor(spec))
    inForeground = true
    Log.i(TAG, "Session service in the foreground (types ${typesFor(spec)}): ${spec.text}")
  }

  internal companion object {
    private const val TAG = "CoveCall"
    private const val ACTION_START = "com.localcall.call.action.START_CALL_SERVICE"
    private const val EXTRA_TEXT = "text"
    private const val EXTRA_MEDIA = "media"
    private const val EXTRA_ACTION = "action"
    private const val EXTRA_REQUEST_ID = "requestId"
    private const val CHANNEL_ID = "ongoing_call"
    const val NOTIFICATION_ID = 0x10CA1
    private const val TASK_REMOVED_STOP_TIMEOUT_MS = 5_000L

    fun typesFor(spec: ServiceSpec): Int {
      var types = 0
      if (Build.VERSION.SDK_INT >= 29) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
      // The camera/microphone types do not exist before API 30.
      if (Build.VERSION.SDK_INT >= 30 && spec.media) {
        types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
      }
      return types
    }

    fun startIntent(context: Context, spec: ServiceSpec, requestId: Int): Intent =
      Intent(context, CallForegroundService::class.java)
        .setAction(ACTION_START)
        .putExtra(EXTRA_TEXT, spec.text)
        .putExtra(EXTRA_MEDIA, spec.media)
        .putExtra(EXTRA_ACTION, spec.action?.name)
        .putExtra(EXTRA_REQUEST_ID, requestId)

    private fun specOf(intent: Intent) =
      ServiceSpec(
        text = intent.getStringExtra(EXTRA_TEXT).orEmpty(),
        media = intent.getBooleanExtra(EXTRA_MEDIA, false),
        action = intent.getStringExtra(EXTRA_ACTION)?.let { name -> ServiceAction.entries.firstOrNull { it.name == name } },
      )

    fun stopIntent(context: Context): Intent = Intent(context, CallForegroundService::class.java)

    fun buildNotification(context: Context, spec: ServiceSpec): Notification {
      NotificationManagerCompat.from(context)
        .createNotificationChannel(
          NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(context.getString(R.string.call_notification_channel))
            .setShowBadge(false)
            .build()
        )
      // MainActivity is singleTask: the launcher intent brings the existing screen forward.
      val contentIntent =
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
          PendingIntent.getActivity(
            context,
            0,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          )
        }
      val builder =
        NotificationCompat.Builder(context, CHANNEL_ID)
          .setSmallIcon(R.drawable.ic_stat_call)
          .setColor(0xFFFFB454.toInt())
          .setContentTitle(context.getString(R.string.app_name))
          .setContentText(spec.text)
          .setContentIntent(contentIntent)
          .setOngoing(true)
          .setOnlyAlertOnce(true)
          .setSilent(true)
          .setCategory(if (spec.media) NotificationCompat.CATEGORY_CALL else NotificationCompat.CATEGORY_SERVICE)
          .setPriority(NotificationCompat.PRIORITY_LOW)
          .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
      spec.action?.let { action ->
        val (label, receiverAction) =
          when (action) {
            ServiceAction.STOP_HOSTING -> R.string.notification_action_stop to CallActionReceiver.ACTION_STOP_SESSION
            ServiceAction.LEAVE_ROOM -> R.string.notification_action_leave to CallActionReceiver.ACTION_STOP_SESSION
            ServiceAction.END_CALL -> R.string.notification_action_end_call to CallActionReceiver.ACTION_END_CALL
          }
        builder.addAction(0, context.getString(label), CallActionReceiver.pendingIntent(context, receiverAction))
      }
      return builder.build()
    }
  }
}
