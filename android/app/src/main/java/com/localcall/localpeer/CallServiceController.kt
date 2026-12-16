package com.localcall.localpeer

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.localcall.call.ServiceSpec
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Process-wide link between [CallForegroundService] (created by the system) and the engine that
 * started it. Pending starts are keyed by request id so a late or stale answer cannot settle the
 * wrong request.
 */
internal object CallServiceBridge {
  private val nextId = AtomicInteger()
  private val pending = ConcurrentHashMap<Int, (Throwable?) -> Unit>()
  private val taskRemovedListener = AtomicReference<(() -> Unit)?>(null)

  fun register(callback: (Throwable?) -> Unit): Int {
    val id = nextId.incrementAndGet()
    pending[id] = callback
    return id
  }

  /** Runs the callback of [id] once; later completions of the same id are ignored. */
  fun complete(id: Int, error: Throwable?) {
    pending.remove(id)?.invoke(error)
  }

  fun setTaskRemovedListener(listener: () -> Unit) {
    taskRemovedListener.set(listener)
  }

  /** Clears [listener] only if it is still the current one (a newer engine may have replaced it). */
  fun clearTaskRemovedListener(listener: () -> Unit) {
    taskRemovedListener.compareAndSet(listener, null)
  }

  /** Returns false when no engine is listening (nothing left to shut down). */
  fun notifyTaskRemoved(): Boolean {
    val listener = taskRemovedListener.get() ?: return false
    listener()
    return true
  }
}

/** Starts, updates and stops [CallForegroundService] on behalf of one engine. */
internal class CallServiceController(private val context: Context, private val loop: ControlLoop) {
  private val ownRequests: MutableSet<Int> = ConcurrentHashMap.newKeySet()

  /**
   * Starts the service, or changes the types and notification of the running one. [onResult]
   * runs once, on an unspecified thread: null when it runs as [spec] asks.
   */
  fun start(spec: ServiceSpec, onResult: (Throwable?) -> Unit) {
    val missing =
      if (!spec.media) {
        emptyList()
      } else {
        MEDIA_PERMISSIONS.filter {
          ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
      }
    if (missing.isNotEmpty()) {
      onResult(SecurityException("the camera/microphone service types need ${missing.joinToString()}"))
      return
    }

    var requestId = 0
    requestId =
      CallServiceBridge.register { error ->
        ownRequests.remove(requestId)
        onResult(error)
      }
    ownRequests += requestId

    try {
      val component = context.startService(CallForegroundService.startIntent(context, spec, requestId))
      if (component == null) {
        CallServiceBridge.complete(requestId, IllegalStateException("CallForegroundService is not declared"))
        return
      }
    } catch (e: RuntimeException) {
      // IllegalStateException / BackgroundServiceStartNotAllowedException when the app is not in
      // the foreground, SecurityException.
      CallServiceBridge.complete(requestId, e)
      return
    }
    // onStartCommand normally answers within milliseconds; never leave the caller hanging.
    loop.schedule(START_TIMEOUT_MS) {
      CallServiceBridge.complete(requestId, TimeoutException("no answer from the service within $START_TIMEOUT_MS ms"))
    }
  }

  /** Replaces the notification of the running service (its types stay). */
  @SuppressLint("MissingPermission") // checked just below
  fun update(spec: ServiceSpec) {
    val manager = NotificationManagerCompat.from(context)
    val allowed =
      Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    // Without the permission the notification is only visible in the task manager; nothing to update.
    if (!allowed || !manager.areNotificationsEnabled()) return
    try {
      manager.notify(
        CallForegroundService.NOTIFICATION_ID,
        CallForegroundService.buildNotification(context, spec),
      )
    } catch (e: RuntimeException) {
      Log.w(TAG, "Could not update the call notification: ${e.message}")
    }
  }

  /** Stops the service and fails starts that have not been answered yet. Idempotent. */
  fun stop() {
    try {
      context.stopService(CallForegroundService.stopIntent(context))
    } catch (e: RuntimeException) {
      Log.w(TAG, "stopService failed: ${e.message}")
    }
    ownRequests.toList().forEach {
      CallServiceBridge.complete(it, CancellationException("the call service was stopped"))
    }
  }

  private companion object {
    const val START_TIMEOUT_MS = 5_000L
    // On API 34+ the camera and microphone service types are refused without these.
    val MEDIA_PERMISSIONS = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
  }
}
