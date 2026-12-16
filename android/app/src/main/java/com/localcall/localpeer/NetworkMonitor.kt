package com.localcall.localpeer

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ScheduledFuture

internal data class NetworkSnapshot(val available: Boolean, val address: String) {
  companion object {
    val NONE = NetworkSnapshot(available = false, address = "")
  }
}

/**
 * Tracks whether a LAN usable for the call exists (Wi-Fi or ethernet with an IPv4 address, or,
 * best effort, this device's own hotspot) and our IPv4 address on it.
 *
 * Confined to the [ControlLoop] except [networkFor], which reads an immutable snapshot. Network
 * callbacks arrive on ConnectivityManager's thread and are re-posted to the loop; callbacks of a
 * stopped registration are recognised by identity and ignored.
 */
internal class NetworkMonitor(
  context: Context,
  private val loop: ControlLoop,
  /** Called on the loop when availability or address changes; `previous` is the last state. */
  private val onChange: (previous: NetworkSnapshot, current: NetworkSnapshot) -> Unit,
) {
  private class Tracked(var isWifi: Boolean, var linkProperties: LinkProperties?)

  private val connectivity: ConnectivityManager? =
    context.applicationContext.getSystemService(ConnectivityManager::class.java)
  private val tracked = HashMap<Network, Tracked>()
  private var callback: Callback? = null
  private var poll: ScheduledFuture<*>? = null
  private var last: NetworkSnapshot = NetworkSnapshot.NONE

  // Read by socket-connect threads; replaced wholesale on the loop. LinkProperties delivered to
  // callbacks are private copies, so sharing them read-only is safe.
  @Volatile private var lanLinks: List<Pair<Network, LinkProperties>> = emptyList()

  private inner class Callback : ConnectivityManager.NetworkCallback() {
    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
      val isWifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
      loop.post {
        if (callback !== this@Callback) return@post
        tracked.getOrPut(network) { Tracked(isWifi, null) }.isWifi = isWifi
        refresh()
      }
    }

    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
      loop.post {
        if (callback !== this@Callback) return@post
        tracked.getOrPut(network) { Tracked(isWifi = false, linkProperties = null) }.linkProperties =
          linkProperties
        refresh()
      }
    }

    override fun onLost(network: Network) {
      loop.post {
        if (callback !== this@Callback) return@post
        tracked.remove(network)
        refresh()
      }
    }
  }

  /** Registers lazily. The first state is a baseline, not a change; it is read via [current]. */
  fun start() {
    if (callback != null) return
    val cm = connectivity ?: return
    val cb = Callback()
    val request =
      NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
        // A Wi-Fi router without an internet uplink is a perfectly good LAN for us.
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()
    try {
      cm.registerNetworkCallback(request, cb)
    } catch (e: RuntimeException) { // SecurityException, TooManyRequestsException
      Log.w(TAG, "Could not register network callback: ${e.message}")
      return
    }
    callback = cb
    // Seed synchronously so the baseline is right immediately rather than after the first
    // callbacks, which would otherwise look like a spurious "network appeared" change.
    seed(cm)
    last = compute()
    // Turning a hotspot on or off produces no callback for the hotspot interface.
    poll = loop.scheduleWithFixedDelay(HOTSPOT_POLL_MS) { refresh() }
  }

  /** Unregisters. Idempotent. */
  fun stop() {
    val cb = callback ?: return
    callback = null
    try {
      connectivity?.unregisterNetworkCallback(cb)
    } catch (e: IllegalArgumentException) {
      // not registered
    }
    poll?.cancel(false)
    poll = null
    tracked.clear()
    lanLinks = emptyList()
    last = NetworkSnapshot.NONE
  }

  /** The state right now (starting the monitor if needed); also emits it if it changed. */
  fun current(): NetworkSnapshot {
    start()
    return if (callback != null) refresh() else compute()
  }

  /** The tracked LAN whose subnet contains [address], if any. Thread-safe. */
  fun networkFor(address: InetAddress): Network? =
    lanLinks
      .firstOrNull { (_, lp) -> lp.linkAddresses.any { sameSubnet(it, address) } }
      ?.first

  private fun refresh(): NetworkSnapshot {
    val snapshot = compute()
    if (snapshot != last) {
      val previous = last
      last = snapshot
      onChange(previous, snapshot)
    }
    return snapshot
  }

  @Suppress("DEPRECATION") // allNetworks: there is no non-deprecated synchronous equivalent
  private fun seed(cm: ConnectivityManager) {
    try {
      for (network in cm.allNetworks) {
        val caps = cm.getNetworkCapabilities(network) ?: continue
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
        val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        if (!isWifi && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
        tracked[network] = Tracked(isWifi, cm.getLinkProperties(network))
      }
    } catch (e: RuntimeException) {
      Log.w(TAG, "Could not read current networks: ${e.message}")
    }
  }

  private fun compute(): NetworkSnapshot {
    val links =
      tracked.entries
        // Deterministic order (Wi-Fi first) so the reported address does not flip between two
        // equally valid networks.
        .sortedWith(compareBy({ if (it.value.isWifi) 0 else 1 }, { it.key.toString() }))
        .mapNotNull { (network, info) -> info.linkProperties?.let { network to it } }
    lanLinks = links
    val address =
      links.firstNotNullOfOrNull { (_, lp) -> usableIpv4(lp) }
        ?: hotspotIpv4(links.mapNotNullTo(HashSet()) { (_, lp) -> lp.interfaceName })
    return if (address != null) NetworkSnapshot(true, address.hostAddress.orEmpty())
    else NetworkSnapshot.NONE
  }

  private fun usableIpv4(lp: LinkProperties): Inet4Address? =
    lp.linkAddresses
      .map { it.address }
      .filterIsInstance<Inet4Address>()
      .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress }

  /**
   * Best effort: a device serving a hotspot has no Wi-Fi client network, but its AP interface has
   * a private IPv4 address. Interface names vary by vendor (ap0, swlan0, softap0, wlan1...).
   */
  private fun hotspotIpv4(knownInterfaces: Set<String>): Inet4Address? =
    try {
      NetworkInterface.getNetworkInterfaces()
        ?.toList()
        .orEmpty()
        .filter { it.name !in knownInterfaces && HOTSPOT_INTERFACE.matches(it.name) }
        .filter { it.isUp && !it.isLoopback }
        .sortedBy { it.name }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .firstOrNull { it.isSiteLocalAddress }
    } catch (e: Exception) { // SocketException, or a RuntimeException from a vendor netlink quirk
      null
    }

  private fun sameSubnet(link: LinkAddress, target: InetAddress): Boolean {
    val ours = link.address.address
    val theirs = target.address
    if (ours.size != theirs.size) return false
    var remaining = link.prefixLength
    var i = 0
    while (remaining > 0 && i < ours.size) {
      val mask = if (remaining >= 8) 0xFF else (0xFF shl (8 - remaining)) and 0xFF
      if ((ours[i].toInt() and mask) != (theirs[i].toInt() and mask)) return false
      remaining -= 8
      i++
    }
    return true
  }

  private companion object {
    const val HOTSPOT_POLL_MS = 5_000L
    val HOTSPOT_INTERFACE = Regex("(ap|swlan|softap|wlan)\\d+")
  }
}
