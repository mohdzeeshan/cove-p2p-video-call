package com.localcall.localpeer

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Apps targeting API 37 need the runtime permission ACCESS_LOCAL_NETWORK for LAN traffic. Its
 * absence rarely shows up as a SecurityException: sockets fail with EPERM/EACCES and NSD with
 * FAILURE_PERMISSION_DENIED. So every error message we build gets an explicit hint when it is
 * missing.
 */
internal object LocalNetworkAccess {
  private const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
  private const val REQUIRED_FROM_SDK = 37

  fun isDenied(context: Context): Boolean =
    Build.VERSION.SDK_INT >= REQUIRED_FROM_SDK &&
      ContextCompat.checkSelfPermission(context, PERMISSION) != PackageManager.PERMISSION_GRANTED

  fun annotate(context: Context, message: String): String =
    if (isDenied(context)) "$message (the local network permission ACCESS_LOCAL_NETWORK is not granted)"
    else message

  fun describe(context: Context, error: Throwable): String =
    annotate(context, error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName)
}
