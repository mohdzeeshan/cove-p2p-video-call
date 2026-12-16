package com.localcall.localpeer

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ScheduledFuture

internal class NsdFailure(message: String) : Exception(message)

/**
 * NSD (mDNS/DNS-SD) advertising and discovery for "_cove._tcp". The host advertises its room id
 * and protocol version as TXT attributes ("room", "v"); discovery reports the room id.
 *
 * Confined to the [ControlLoop]: every public method must be called on it, and every NsdManager
 * callback is re-posted to it, so no state here needs a lock.
 *
 * NsdManager hazards handled here:
 * - A listener object can only be used for one operation, so each one gets a fresh listener.
 * - stopServiceDiscovery / unregisterService throw IllegalArgumentException for a listener
 *   NsdManager no longer knows (after a failure or stop callback). We track that and also catch.
 * - Before API 34 only one resolve may run at a time (FAILURE_ALREADY_ACTIVE otherwise), so
 *   resolves are queued. On API 34+ registerServiceInfoCallback is used instead; it also reports
 *   later address changes of a host, which the client's reconnect flow benefits from.
 * - The system may rename a registered service on conflict; the final name is reported.
 * - Callbacks can stall on some devices, so starts and resolves have timeouts.
 */
internal class NsdController(
  context: Context,
  private val loop: ControlLoop,
  private val listener: Listener,
) {
  interface Listener {
    /** [roomId] comes from the TXT record; '' if the host did not publish one. */
    fun onHostFound(serviceName: String, address: String, port: Int, roomId: String)

    fun onHostLost(serviceName: String)
  }

  private data class Endpoint(val address: String, val port: Int, val roomId: String)

  private val appContext = context.applicationContext
  private val nsd: NsdManager? = appContext.getSystemService(NsdManager::class.java)
  private val wifi: WifiManager? = appContext.getSystemService(WifiManager::class.java)
  private val discoveryMulticastLock = MulticastLockHolder(wifi, "Cove-discovery")
  // Wi-Fi drivers may filter multicast in power save; the host must still hear mDNS queries.
  private val advertiseMulticastLock = MulticastLockHolder(wifi, "Cove-advertise")

  private var registration: Registration? = null
  private var discovery: Discovery? = null
  private val resolveQueue = LegacyResolveQueue()

  // ---- Registration ----------------------------------------------------------------------------

  private inner class Registration(
    val requestedName: String,
    val port: Int,
    var onResult: ((Result<String>) -> Unit)?,
  ) {
    /** Final name once registered (the system may have renamed it). */
    var serviceName: String? = null
    /** True while NsdManager holds [nsdListener]; unregisterService() throws otherwise. */
    var listenerActive = true
    var timeout: ScheduledFuture<*>? = null

    val nsdListener =
      object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo?) {
          loop.post { onRegistered(this@Registration, info?.serviceName) }
        }

        override fun onRegistrationFailed(info: NsdServiceInfo?, errorCode: Int) {
          loop.post { onRegistrationFailed(this@Registration, errorCode) }
        }

        override fun onServiceUnregistered(info: NsdServiceInfo?) {
          loop.post { listenerActive = false }
        }

        override fun onUnregistrationFailed(info: NsdServiceInfo?, errorCode: Int) {
          loop.post {
            listenerActive = false
            Log.w(TAG, "NSD unregistration failed: ${failureText(errorCode)}")
          }
        }
      }

    fun complete(result: Result<String>) {
      val callback = onResult ?: return
      onResult = null
      callback(result)
    }
  }

  /**
   * Advertises [name] on [port] with TXT [attributes]. [onResult] runs once on the loop with the
   * final service name, or an [NsdFailure] (including when [unregister] cancels a pending
   * registration).
   */
  fun register(name: String, port: Int, attributes: Map<String, String>, onResult: (Result<String>) -> Unit) {
    val manager = nsd
    if (manager == null) {
      onResult(Result.failure(NsdFailure("Network service discovery is not available")))
      return
    }
    unregister(NsdFailure("Superseded by a new registration"))
    val reg = Registration(name, port, onResult)
    registration = reg
    advertiseMulticastLock.acquire()
    val info =
      NsdServiceInfo().apply {
        serviceName = name
        serviceType = SERVICE_TYPE
        setPort(port)
      }
    try {
      attributes.forEach { (key, value) -> info.setAttribute(key, value) }
    } catch (e: IllegalArgumentException) { // key/value too long for a TXT record
      Log.w(TAG, "Invalid TXT attribute: ${e.message}")
    }
    try {
      manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, reg.nsdListener)
    } catch (e: RuntimeException) { // IllegalArgumentException, SecurityException
      reg.listenerActive = false
      endRegistration(reg, NsdFailure("Could not register the service: ${describe(e)}"))
      return
    }
    reg.timeout =
      loop.schedule(START_TIMEOUT_MS) {
        if (registration === reg && reg.serviceName == null) {
          unregister(NsdFailure("NSD registration did not complete within $START_TIMEOUT_MS ms"))
        }
      }
  }

  /**
   * Withdraws the advertisement. A registration still pending gets [cause] as its result.
   * Idempotent.
   */
  fun unregister(cause: NsdFailure = NsdFailure("Hosting was stopped before NSD registration completed")) {
    val reg = registration ?: return
    if (reg.listenerActive) {
      reg.listenerActive = false
      try {
        nsd?.unregisterService(reg.nsdListener)
      } catch (e: IllegalArgumentException) {
        // NsdManager had already dropped the listener.
      } catch (e: RuntimeException) {
        Log.w(TAG, "unregisterService failed: ${e.message}")
      }
    }
    endRegistration(reg, cause)
  }

  private fun endRegistration(reg: Registration, cause: NsdFailure) {
    if (registration === reg) {
      registration = null
      advertiseMulticastLock.release()
    }
    reg.timeout?.cancel(false)
    reg.complete(Result.failure(cause))
  }

  private fun onRegistered(reg: Registration, name: String?) {
    if (registration !== reg) return // withdrawn meanwhile; unregisterService() already went out
    reg.timeout?.cancel(false)
    val finalName = name ?: reg.requestedName
    reg.serviceName = finalName
    reg.complete(Result.success(finalName))
  }

  private fun onRegistrationFailed(reg: Registration, errorCode: Int) {
    reg.listenerActive = false
    if (registration !== reg) return
    endRegistration(reg, NsdFailure("NSD registration failed: ${failureText(errorCode)}"))
  }

  // ---- Discovery -------------------------------------------------------------------------------

  private inner class Discovery {
    val waiters = ArrayList<(NsdFailure?) -> Unit>()
    var started = false
    /** True while NsdManager holds [nsdListener]; stopServiceDiscovery() throws otherwise. */
    var listenerActive = true
    var timeout: ScheduledFuture<*>? = null
    /** What we last reported per service name, to report only real changes. */
    val reported = HashMap<String, Endpoint>()
    val infoCallbacks: InfoCallbackTracker? =
      if (Build.VERSION.SDK_INT >= 34) InfoCallbackTracker(this) else null

    val nsdListener =
      object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String?) {
          loop.post { onDiscoveryStarted(this@Discovery) }
        }

        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
          loop.post { onStartDiscoveryFailed(this@Discovery, errorCode) }
        }

        override fun onDiscoveryStopped(serviceType: String?) {
          loop.post { onDiscoveryStopped(this@Discovery) }
        }

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
          loop.post { listenerActive = false }
        }

        override fun onServiceFound(info: NsdServiceInfo?) {
          if (info != null) loop.post { onServiceFound(this@Discovery, info) }
        }

        override fun onServiceLost(info: NsdServiceInfo?) {
          if (info != null) loop.post { onServiceLost(this@Discovery, info) }
        }
      }

    fun completeWaiters(failure: NsdFailure?) {
      val pending = waiters.toList()
      waiters.clear()
      pending.forEach { it(failure) }
    }
  }

  /**
   * Starts discovery, or restarts it if already running (fresh listener, empty "reported" set), so
   * every host still present is reported again. [onResult] runs once on the loop.
   */
  fun startDiscovery(onResult: (NsdFailure?) -> Unit) {
    val manager = nsd
    if (manager == null) {
      onResult(NsdFailure("Network service discovery is not available"))
      return
    }
    val session = Discovery()
    discovery?.let { previous ->
      // Callers still waiting for the previous start are answered by this one.
      if (!previous.started) {
        session.waiters += previous.waiters
        previous.waiters.clear()
      }
      endSession(previous)
    }
    session.waiters += onResult
    discovery = session
    discoveryMulticastLock.acquire()
    try {
      manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, session.nsdListener)
    } catch (e: RuntimeException) { // IllegalArgumentException, SecurityException
      session.listenerActive = false
      failSession(session, NsdFailure("Could not start NSD discovery: ${describe(e)}"))
      return
    }
    session.timeout =
      loop.schedule(START_TIMEOUT_MS) {
        if (discovery === session && !session.started) {
          failSession(session, NsdFailure("NSD discovery did not start within $START_TIMEOUT_MS ms"))
        }
      }
  }

  /** Stops discovery and releases the multicast lock. Idempotent. */
  fun stopDiscovery() {
    val session = discovery ?: return
    discovery = null
    endSession(session)
    discoveryMulticastLock.release()
    session.completeWaiters(NsdFailure("Discovery was stopped before it started"))
  }

  /** Releases everything this controller holds. */
  fun release() {
    stopDiscovery()
    unregister()
    resolveQueue.clear()
  }

  private fun failSession(session: Discovery, failure: NsdFailure) {
    if (discovery === session) {
      discovery = null
      discoveryMulticastLock.release()
    }
    endSession(session)
    session.completeWaiters(failure)
  }

  /** Stops the platform side of [session]; its waiters are left to the caller. */
  private fun endSession(session: Discovery) {
    session.timeout?.cancel(false)
    if (session.listenerActive) {
      session.listenerActive = false
      try {
        nsd?.stopServiceDiscovery(session.nsdListener)
      } catch (e: IllegalArgumentException) {
        // NsdManager had already dropped the listener.
      } catch (e: RuntimeException) {
        Log.w(TAG, "stopServiceDiscovery failed: ${e.message}")
      }
    }
    if (Build.VERSION.SDK_INT >= 34) session.infoCallbacks?.stopAll()
    resolveQueue.cancel(session)
    session.reported.clear()
  }

  private fun onDiscoveryStarted(session: Discovery) {
    if (discovery !== session || session.started) return
    session.started = true
    session.timeout?.cancel(false)
    session.completeWaiters(null)
  }

  private fun onStartDiscoveryFailed(session: Discovery, errorCode: Int) {
    session.listenerActive = false
    if (discovery !== session) return
    failSession(session, NsdFailure("NSD discovery failed: ${failureText(errorCode)}"))
  }

  private fun onDiscoveryStopped(session: Discovery) {
    session.listenerActive = false
    if (discovery !== session) return
    // We did not ask for this. Withdraw what we reported so the UI does not show stale hosts.
    Log.w(TAG, "NSD discovery was stopped by the system")
    val lost = session.reported.keys.toList()
    failSession(session, NsdFailure("NSD discovery was stopped by the system"))
    lost.forEach(listener::onHostLost)
  }

  private fun onServiceFound(session: Discovery, info: NsdServiceInfo) {
    if (discovery !== session) return
    val name = info.serviceName ?: return
    if (name == registration?.serviceName) return // our own advertisement
    if (Build.VERSION.SDK_INT >= 34) {
      session.infoCallbacks?.track(info)
    } else {
      resolveQueue.enqueue(session, info)
    }
  }

  private fun onServiceLost(session: Discovery, info: NsdServiceInfo) {
    if (discovery !== session) return
    val name = info.serviceName ?: return
    if (Build.VERSION.SDK_INT >= 34) session.infoCallbacks?.untrack(name)
    resolveQueue.remove(session, name)
    if (session.reported.remove(name) != null) listener.onHostLost(name)
  }

  /** Both resolve paths end here, on the loop. */
  private fun onResolved(session: Discovery, info: NsdServiceInfo) {
    if (discovery !== session) return
    val name = info.serviceName ?: return
    val address = ipv4Of(info)
    if (address == null) {
      Log.d(TAG, "Service '$name' has no IPv4 address; not reported")
      return
    }
    val port = info.port
    if (port !in 1..65535 || isOwnService(name, address, port)) return
    val endpoint = Endpoint(address.hostAddress ?: return, port, roomIdOf(info))
    if (session.reported[name] == endpoint) return
    session.reported[name] = endpoint
    listener.onHostFound(name, endpoint.address, endpoint.port, endpoint.roomId)
  }

  private fun roomIdOf(info: NsdServiceInfo): String =
    try {
      info.attributes[TXT_ROOM]?.toString(Charsets.UTF_8)?.trim().orEmpty()
    } catch (e: RuntimeException) {
      ""
    }

  @Suppress("DEPRECATION") // NsdServiceInfo.host is the only address field before API 34
  private fun ipv4Of(info: NsdServiceInfo): Inet4Address? {
    val candidates: List<InetAddress> =
      if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
    val ipv4 =
      candidates.filterIsInstance<Inet4Address>().filter {
        !it.isLoopbackAddress && !it.isAnyLocalAddress
      }
    return ipv4.firstOrNull { !it.isLinkLocalAddress } ?: ipv4.firstOrNull()
  }

  private fun isOwnService(name: String, address: Inet4Address, port: Int): Boolean {
    val reg = registration ?: return false
    if (name == reg.serviceName) return true
    // Discovery can see our service before onServiceRegistered tells us its final name.
    return port == reg.port && address in localIpv4Addresses()
  }

  private fun localIpv4Addresses(): Set<InetAddress> =
    try {
      NetworkInterface.getNetworkInterfaces()
        ?.toList()
        .orEmpty()
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .toSet()
    } catch (e: Exception) { // SocketException, or a RuntimeException from a vendor netlink quirk
      emptySet()
    }

  // ---- Resolution before API 34: one at a time --------------------------------------------------

  private inner class LegacyResolveQueue {
    private inner class Request(val session: Discovery, val info: NsdServiceInfo, val attempt: Int)

    private val pending = ArrayDeque<Request>()
    private var inFlight: Request? = null
    private var watchdog: ScheduledFuture<*>? = null

    fun enqueue(session: Discovery, info: NsdServiceInfo) {
      val name = info.serviceName
      val duplicate =
        (inFlight?.let { it.session === session && it.info.serviceName == name } ?: false) ||
          pending.any { it.session === session && it.info.serviceName == name }
      if (duplicate) return
      pending.addLast(Request(session, info, attempt = 1))
      pump()
    }

    fun remove(session: Discovery, name: String) {
      pending.removeAll { it.session === session && it.info.serviceName == name }
    }

    /** Drops queued work of [session]. An in-flight resolve cannot be cancelled before API 34; its result is ignored. */
    fun cancel(session: Discovery) {
      pending.removeAll { it.session === session }
    }

    fun clear() {
      pending.clear()
    }

    private fun pump() {
      if (inFlight != null) return
      while (true) {
        val next = pending.removeFirstOrNull() ?: return
        if (next.session !== discovery) continue
        inFlight = next
        val resolveListener =
          object : NsdManager.ResolveListener {
            override fun onServiceResolved(info: NsdServiceInfo?) {
              loop.post { finish(next, info, null) }
            }

            override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
              loop.post { finish(next, null, errorCode) }
            }
          }
        try {
          @Suppress("DEPRECATION") nsd?.resolveService(next.info, resolveListener)
        } catch (e: RuntimeException) {
          Log.w(TAG, "resolveService failed: ${e.message}")
          inFlight = null
          continue
        }
        watchdog =
          loop.schedule(RESOLVE_TIMEOUT_MS) {
            // Some devices never answer a resolve; don't let one stuck request block the queue.
            if (inFlight === next) {
              Log.w(TAG, "Resolve of '${next.info.serviceName}' timed out")
              inFlight = null
              pump()
            }
          }
        return
      }
    }

    private fun finish(request: Request, resolved: NsdServiceInfo?, errorCode: Int?) {
      if (inFlight !== request) return // the watchdog already gave up on it
      inFlight = null
      watchdog?.cancel(false)
      when {
        resolved != null -> onResolved(request.session, resolved)
        errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && request.attempt < MAX_RESOLVE_ATTEMPTS ->
          // Usually a resolve we abandoned (watchdog) still running in the system service.
          loop.schedule(RESOLVE_RETRY_DELAY_MS) {
            if (request.session === discovery) {
              pending.addLast(Request(request.session, request.info, request.attempt + 1))
              pump()
            }
          }
        else ->
          Log.w(TAG, "Resolve of '${request.info.serviceName}' failed: ${failureText(errorCode ?: -1)}")
      }
      pump()
    }
  }

  // ---- Resolution on API 34+: per-service info callbacks ---------------------------------------

  @RequiresApi(34)
  private inner class InfoCallbackTracker(private val session: Discovery) {
    private val callbacks = HashMap<String, NsdManager.ServiceInfoCallback>()

    fun track(info: NsdServiceInfo) {
      val manager = nsd ?: return
      val name = info.serviceName ?: return
      if (name in callbacks) return
      // Callbacks are delivered on the loop (asExecutor), so they can touch our state directly.
      val callback =
        object : NsdManager.ServiceInfoCallback {
          override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
            if (callbacks[name] !== this) return
            callbacks.remove(name)
            Log.w(TAG, "Info callback for '$name' failed: ${failureText(errorCode)}")
            if (errorCode != FAILURE_PERMISSION_DENIED) resolveQueue.enqueue(session, info)
          }

          override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
            if (callbacks[name] === this) onResolved(session, serviceInfo)
          }

          // The discovery listener's onServiceLost is the single source of onHostLost.
          override fun onServiceLost() = Unit

          override fun onServiceInfoCallbackUnregistered() = Unit
        }
      callbacks[name] = callback
      try {
        manager.registerServiceInfoCallback(info, loop.asExecutor, callback)
      } catch (e: RuntimeException) { // IllegalArgumentException, SecurityException
        callbacks.remove(name)
        Log.w(TAG, "registerServiceInfoCallback failed for '$name': ${e.message}")
        resolveQueue.enqueue(session, info)
      }
    }

    fun untrack(name: String) {
      callbacks.remove(name)?.let(::unregisterQuietly)
    }

    fun stopAll() {
      callbacks.values.forEach(::unregisterQuietly)
      callbacks.clear()
    }

    private fun unregisterQuietly(callback: NsdManager.ServiceInfoCallback) {
      try {
        nsd?.unregisterServiceInfoCallback(callback)
      } catch (e: IllegalArgumentException) {
        // Registration had failed or was already undone.
      } catch (e: RuntimeException) {
        Log.w(TAG, "unregisterServiceInfoCallback failed: ${e.message}")
      }
    }
  }

  // ---- Helpers ---------------------------------------------------------------------------------

  private fun describe(error: Throwable): String = LocalNetworkAccess.describe(appContext, error)

  private fun failureText(errorCode: Int): String {
    val text =
      when (errorCode) {
        NsdManager.FAILURE_INTERNAL_ERROR -> "internal error"
        NsdManager.FAILURE_ALREADY_ACTIVE -> "operation already active"
        NsdManager.FAILURE_MAX_LIMIT -> "too many outstanding requests"
        FAILURE_BAD_PARAMETERS -> "bad parameters"
        FAILURE_PERMISSION_DENIED -> "permission denied"
        else -> "error"
      }
    return LocalNetworkAccess.annotate(appContext, "$text (code $errorCode)")
  }

  /** Held while needed; not reference counted, so acquire/release are idempotent. */
  private class MulticastLockHolder(wifi: WifiManager?, tag: String) {
    private val lock: WifiManager.MulticastLock? =
      try {
        wifi?.createMulticastLock(tag)?.apply { setReferenceCounted(false) }
      } catch (e: RuntimeException) {
        Log.w(TAG, "Could not create multicast lock: ${e.message}")
        null
      }

    fun acquire() {
      try {
        lock?.takeUnless { it.isHeld }?.acquire()
      } catch (e: RuntimeException) { // SecurityException without CHANGE_WIFI_MULTICAST_STATE
        Log.w(TAG, "Could not acquire multicast lock: ${e.message}")
      }
    }

    fun release() {
      try {
        lock?.takeIf { it.isHeld }?.release()
      } catch (e: RuntimeException) {
        Log.w(TAG, "Could not release multicast lock: ${e.message}")
      }
    }
  }

  companion object {
    const val SERVICE_TYPE = com.localcall.call.NSD_SERVICE_TYPE
    const val TXT_ROOM = "room"
    const val TXT_VERSION = "v"
    private const val START_TIMEOUT_MS = 10_000L
    private const val RESOLVE_TIMEOUT_MS = 8_000L
    private const val RESOLVE_RETRY_DELAY_MS = 300L
    private const val MAX_RESOLVE_ATTEMPTS = 3
    // NsdManager constants added in API 34/37; the values are stable and safe to use earlier.
    private const val FAILURE_BAD_PARAMETERS = 6
    private const val FAILURE_PERMISSION_DENIED = 7
  }
}
