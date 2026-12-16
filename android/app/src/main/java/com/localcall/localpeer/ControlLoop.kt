package com.localcall.localpeer

import android.util.Log
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A single background thread that owns all NSD, network-monitor and hosting state. Work and system
 * callbacks are posted here instead of sharing that state under locks, which also serialises the
 * events those components emit.
 *
 * Every entry point tolerates being called after [shutdown] (system callbacks can arrive late):
 * the work is dropped instead of throwing RejectedExecutionException on a system thread.
 */
internal class ControlLoop(name: String) {
  private val executor =
    ScheduledThreadPoolExecutor(1, namedThreadFactory(name)).apply {
      removeOnCancelPolicy = true
      // On shutdown, drop pending timeouts and polls. Tasks that are already due (everything
      // posted with delay 0, e.g. the final cleanup) still run.
      executeExistingDelayedTasksAfterShutdownPolicy = false
    }

  /** For platform APIs that deliver callbacks to an Executor (NsdManager on API 34+). */
  val asExecutor: Executor = Executor { task -> post { task.run() } }

  /** @return false if the loop has been shut down and [task] will never run. */
  fun post(task: () -> Unit): Boolean =
    try {
      executor.execute { runSafely(task) }
      true
    } catch (_: RejectedExecutionException) {
      false
    }

  fun schedule(delayMs: Long, task: () -> Unit): ScheduledFuture<*>? =
    try {
      executor.schedule(Runnable { runSafely(task) }, delayMs, TimeUnit.MILLISECONDS)
    } catch (_: RejectedExecutionException) {
      null
    }

  fun scheduleWithFixedDelay(delayMs: Long, task: () -> Unit): ScheduledFuture<*>? =
    try {
      executor.scheduleWithFixedDelay(
        { runSafely(task) },
        delayMs,
        delayMs,
        TimeUnit.MILLISECONDS,
      )
    } catch (_: RejectedExecutionException) {
      null
    }

  /** Lets already-posted tasks finish, then ends the thread. */
  fun shutdown() {
    executor.shutdown()
  }

  private fun runSafely(task: () -> Unit) {
    try {
      task()
    } catch (e: RuntimeException) {
      // An uncaught exception here would kill the loop thread and crash the app.
      Log.e(TAG, "Control loop task failed", e)
    }
  }
}
