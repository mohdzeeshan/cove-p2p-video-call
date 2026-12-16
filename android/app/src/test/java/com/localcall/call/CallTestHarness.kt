package com.localcall.call

import java.io.IOException
import java.util.PriorityQueue
import kotlin.random.Random

/*
 * Deterministic test doubles for CallController: one virtual clock shared by every phone, an
 * in-memory network that behaves like SignalingTransport (ids per side, FIFO lines, lines queued
 * before a close are still delivered, same-address replacement, "busy" for a second device), and
 * fakes of the media engine, NSD and device services. Everything runs on the test thread.
 */

/** A virtual single-threaded loop with timers. Tasks run in (time, order) order. */
internal class VirtualScheduler : CallScheduler {
  private class Task(val at: Long, val seq: Long, val run: () -> Unit) {
    var cancelled = false
  }

  private val queue = PriorityQueue(compareBy<Task>({ it.at }, { it.seq }))
  private var seq = 0L
  var now = 0L
    private set

  override fun post(task: () -> Unit) {
    add(0, task)
  }

  override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
    val t = add(delayMs, task)
    return Cancellable { t.cancelled = true }
  }

  override fun monotonicMs(): Long = now

  override fun wallClockMs(): Long = EPOCH + now

  private fun add(delayMs: Long, run: () -> Unit): Task =
    Task(now + delayMs.coerceAtLeast(0), seq++, run).also { queue.add(it) }

  /** Runs everything that is due now, including what those tasks post. */
  fun runUntilIdle() = advanceBy(0)

  /** Moves the clock forward by [ms], running every task that falls due on the way. */
  fun advanceBy(ms: Long) {
    val end = now + ms
    var steps = 0
    while (true) {
      val next = queue.peek() ?: break
      if (next.at > end) break
      queue.poll()
      if (next.cancelled) continue
      now = next.at
      next.run()
      check(++steps < 1_000_000) { "runaway task loop" }
    }
    now = end
  }

  companion object {
    const val EPOCH = 1_700_000_000_000L
  }
}

/** What an endpoint's owner sees of its connections (the CallController's signaling events). */
internal interface SignalingEvents {
  fun connected(id: Int, remoteAddress: String)

  fun message(id: Int, line: String)

  fun disconnected(id: Int, reason: String, message: String)
}

/** An in-memory LAN of phones, each with a [SignalingPort]. */
internal class FakeNetwork(private val scheduler: VirtualScheduler) {
  private val endpoints = ArrayList<Endpoint>()
  private var nextId = 100

  inner class Link(val host: Endpoint, val client: Endpoint) {
    val hostId = nextId++
    val clientId = nextId++
    var hostOpen = true
    var clientOpen = true
    /** False once bytes no longer flow (graceful close completed, or a drop). */
    var alive = true

    fun idOf(side: Endpoint) = if (side === host) hostId else clientId

    fun isOpen(side: Endpoint) = if (side === host) hostOpen else clientOpen

    fun setClosed(side: Endpoint) {
      if (side === host) hostOpen = false else clientOpen = false
    }

    fun other(side: Endpoint) = if (side === host) client else host
  }

  private val links = ArrayList<Link>()

  fun endpoint(address: String): Endpoint = Endpoint(address).also { endpoints += it }

  inner class Endpoint(val address: String) : SignalingPort {
    lateinit var events: SignalingEvents
    var preferredPort = 47800
    var bindFailure: IOException? = null
    var serverPort: Int? = null
      private set
    /** False: this phone is off the network; connects to or from it fail. */
    var reachable = true
    val sent = ArrayList<String>()
    val connectAttemptTimes = ArrayList<Long>()
    private var pendingConnect: Any? = null

    override fun startServer(): Int {
      bindFailure?.let { throw it }
      check(serverPort == null) { "server already running" }
      serverPort = preferredPort
      return preferredPort
    }

    override fun stopServer() {
      serverPort = null
    }

    /** Test hook: the server now listens on another port. */
    fun movePort(port: Int) {
      serverPort = port
    }

    override fun connect(host: String, port: Int, onResult: (ConnectOutcome) -> Unit) {
      connectAttemptTimes += scheduler.now
      if (pendingConnect != null || openLink() != null) {
        scheduler.post { onResult(ConnectOutcome.AlreadyConnected) }
        return
      }
      val token = Any()
      pendingConnect = token
      scheduler.post {
        if (pendingConnect !== token) return@post // cancelled; already answered
        pendingConnect = null
        val target = endpoints.firstOrNull { it.address == host && it.serverPort == port }
        if (target == null || !reachable || !target.reachable) {
          onResult(ConnectOutcome.Failed("Could not connect to $host:$port: unreachable"))
        } else {
          accept(target, this, onResult)
        }
      }
    }

    override fun send(connectionId: Int, line: String) {
      val link = links.firstOrNull { it.idOf(this) == connectionId && it.isOpen(this) } ?: return
      sent += line
      val receiver = link.other(this)
      scheduler.post {
        if (link.alive && link.isOpen(receiver)) receiver.events.message(link.idOf(receiver), line)
      }
    }

    override fun close(connectionId: Int?) {
      if (connectionId == null) {
        pendingConnect = null // its onResult is not called by the fake; the controller ignores it anyway
      }
      val link =
        links.firstOrNull { it.isOpen(this) && (connectionId == null || it.idOf(this) == connectionId) } ?: return
      link.setClosed(this)
      val id = link.idOf(this)
      scheduler.post { events.disconnected(id, "local", "Connection closed locally") }
      // Posted after the lines already sent, so those are delivered first (graceful close).
      val other = link.other(this)
      scheduler.post {
        link.alive = false
        if (link.isOpen(other)) {
          link.setClosed(other)
          other.events.disconnected(link.idOf(other), "remote", "Peer closed the connection")
        }
      }
    }

    fun openLink(): Link? = links.lastOrNull { it.isOpen(this) && (it.host === this || it.client === this) }

    /** The open link of this host whose client is [client]. */
    fun linkWith(client: Endpoint): Link? = links.lastOrNull { it.host === this && it.client === client && it.hostOpen }
  }

  private fun accept(host: Endpoint, client: Endpoint, onResult: (ConnectOutcome) -> Unit) {
    val existing = links.lastOrNull { it.host === host && it.hostOpen }
    if (existing != null) {
      if (existing.client.address == client.address) {
        // Same address: a reconnect replaces the stale socket (SignalingTransport behaviour).
        existing.alive = false
        existing.hostOpen = false
        host.events.disconnected(existing.hostId, "remote", "Peer reconnected; previous connection replaced")
      } else {
        // A second device: the transport answers busy and closes.
        val busy = Link(host, client)
        busy.hostOpen = false
        links += busy
        scheduler.post { client.events.connected(busy.clientId, host.address) }
        scheduler.post { onResult(ConnectOutcome.Connected) }
        scheduler.post { if (busy.clientOpen) client.events.message(busy.clientId, "{\"t\":\"busy\"}") }
        scheduler.post {
          busy.alive = false
          if (busy.clientOpen) {
            busy.clientOpen = false
            client.events.disconnected(busy.clientId, "remote", "Peer closed the connection")
          }
        }
        return
      }
    }
    val link = Link(host, client)
    links += link
    scheduler.post { host.events.connected(link.hostId, client.address) }
    scheduler.post { client.events.connected(link.clientId, host.address) }
    scheduler.post { onResult(ConnectOutcome.Connected) }
  }

  /**
   * The link dies without a goodbye. Each side notices after its delay (heartbeat timeout), or
   * never if the delay is null (e.g. it reconnects first).
   */
  fun drop(link: Link, hostNoticesAfterMs: Long? = 0, clientNoticesAfterMs: Long? = 0) {
    link.alive = false
    hostNoticesAfterMs?.let {
      scheduler.schedule(it) {
        if (link.hostOpen) {
          link.hostOpen = false
          link.host.events.disconnected(link.hostId, "timeout", "No data from the peer for 6000 ms")
        }
      }
    }
    clientNoticesAfterMs?.let {
      scheduler.schedule(it) {
        if (link.clientOpen) {
          link.clientOpen = false
          link.client.events.disconnected(link.clientId, "timeout", "No data from the peer for 6000 ms")
        }
      }
    }
  }
}

internal class FakeDiscovery(private val scheduler: CallScheduler) : DiscoveryPort {
  var advertiseFailure: String? = null
  val advertised = ArrayList<Triple<String, Int, Map<String, String>>>()
  var advertising = false
  var browsing = false
  var browseFailure: String? = null
  var browseStarts = 0

  override fun advertise(name: String, port: Int, attributes: Map<String, String>, onResult: (Result<String>) -> Unit) {
    advertised += Triple(name, port, attributes)
    val failure = advertiseFailure
    advertising = failure == null
    scheduler.post {
      onResult(if (failure == null) Result.success(name) else Result.failure(IllegalStateException(failure)))
    }
  }

  override fun stopAdvertising() {
    advertising = false
  }

  override fun startBrowsing(onResult: (Throwable?) -> Unit) {
    browseStarts++
    val failure = browseFailure
    browsing = failure == null
    scheduler.post { onResult(failure?.let { IllegalStateException(it) }) }
  }

  override fun stopBrowsing() {
    browsing = false
  }
}

internal class FakeMedia(private val scheduler: CallScheduler) : MediaEngine {
  val commands = ArrayList<String>()
  val live = LinkedHashSet<Int>()
  var lastCallId = 0
  private var listener: MediaEngine.Listener? = null
  private var offers = 0

  /** Hold SDP results until [releaseSdp], to test what arrives meanwhile. */
  var holdSdp = false
  private val held = ArrayList<() -> Unit>()

  fun releaseSdp() {
    val pending = held.toList()
    held.clear()
    pending.forEach { scheduler.post(it) }
  }

  private fun complete(result: () -> Unit) {
    if (holdSdp) held += result else scheduler.post(result)
  }

  override fun start(callId: Int, settings: MediaSettings, listener: MediaEngine.Listener) {
    commands += "start mic=${settings.micEnabled} cam=${settings.cameraEnabled} suspended=${settings.audioSuspended}"
    live += callId
    lastCallId = callId
    this.listener = listener
  }

  override fun openPeer(callId: Int) {
    commands += "openPeer"
  }

  override fun createOffer(callId: Int, iceRestart: Boolean, onResult: (Result<String>) -> Unit) {
    commands += "createOffer restart=$iceRestart"
    val sdp = "offer-${++offers}"
    complete { onResult(Result.success(sdp)) }
  }

  override fun acceptOffer(callId: Int, sdp: String, onResult: (Result<String>) -> Unit) {
    commands += "acceptOffer $sdp"
    complete { onResult(Result.success("answer-to-$sdp")) }
  }

  override fun acceptAnswer(callId: Int, sdp: String, onResult: (Result<Unit>) -> Unit) {
    commands += "acceptAnswer $sdp"
    complete { onResult(Result.success(Unit)) }
  }

  override fun addRemoteCandidate(callId: Int, candidate: IceCandidateInfo) {
    commands += "addRemoteCandidate ${candidate.candidate}"
  }

  override fun setMicEnabled(callId: Int, enabled: Boolean) {
    commands += "mic $enabled"
  }

  override fun setCameraEnabled(callId: Int, enabled: Boolean, facing: Facing) {
    commands += "camera $enabled ${facing.wire}"
  }

  override fun switchCamera(callId: Int, target: Facing, onResult: (Result<Facing>) -> Unit) {
    commands += "switchCamera ${target.wire}"
    scheduler.post { onResult(Result.success(target)) }
  }

  override fun setAudioSuspended(callId: Int, suspended: Boolean) {
    commands += "audioSuspended $suspended"
  }

  override fun restartCamera(callId: Int) {
    commands += "restartCamera"
  }

  override fun stop(callId: Int) {
    commands += "stop"
    live -= callId
  }

  fun ice(state: IceState) {
    val id = lastCallId
    scheduler.post { listener?.onIceState(id, state) }
  }

  fun localCandidate(candidate: String) {
    val id = lastCallId
    scheduler.post { listener?.onLocalCandidate(id, IceCandidateInfo(candidate, "0", 0)) }
  }

  fun event(block: MediaEngine.Listener.(Int) -> Unit) {
    val id = lastCallId
    scheduler.post { listener?.block(id) }
  }
}

internal class FakeDevice(private val scheduler: CallScheduler, address: String) : DeviceServices {
  var callPermissions = true
  var localNetworkDenied = false
  var networkState = NetworkState(true, address)
  var focusGranted = true
  var refocusGranted = true
  var audioActive = false
  /** Output devices the phone reports at start-up (a phone with an earpiece, no headsets). */
  val initialRoutes = setOf(AudioRoute.SPEAKER, AudioRoute.EARPIECE)
  /** The last route handed over (kept after the call so tests can read it). */
  var route: AudioRoute? = null
  val routeLog = ArrayList<AudioRoute>()
  val speakerOn: Boolean?
    get() = route?.let { it == AudioRoute.SPEAKER }

  /** Any start or type change of the session service fails with this while set. */
  var serviceFailure: String? = null
  var sessionRunning = false
  var sessionMedia = false
  /** The spec on display (started or updated). */
  var session: ServiceSpec? = null
  val sessionLog = ArrayList<String>()
  /** The service holds the camera/microphone types, i.e. what the call needs. */
  val serviceRunning: Boolean
    get() = sessionRunning && sessionMedia
  /** Starts with camera/microphone types. */
  var serviceStarts = 0
  val serviceTexts = ArrayList<String>()
  private var serviceGeneration = 0

  override fun hasCallPermissions() = callPermissions

  override fun isLocalNetworkPermissionDenied() = localNetworkDenied

  override fun defaultDisplayName() = "Pixel"

  override fun network() = networkState

  override fun startCallAudio(route: AudioRoute): Boolean {
    audioActive = true
    this.route = route
    routeLog += route
    return focusGranted
  }

  override fun stopCallAudio() {
    audioActive = false
  }

  override fun setAudioRoute(route: AudioRoute) {
    check(audioActive) { "route set without call audio" }
    this.route = route
    routeLog += route
  }

  override fun requestAudioFocusAgain() = refocusGranted

  var audioRefreshes = 0

  override fun refreshCallAudio() {
    audioRefreshes++
  }

  override fun startSessionService(spec: ServiceSpec, onResult: (Throwable?) -> Unit) {
    if (spec.media) serviceStarts++
    serviceTexts += spec.text
    sessionLog += "start media=${spec.media} '${spec.text}'"
    val failure = serviceFailure
    val generation = serviceGeneration
    scheduler.post {
      when {
        failure != null -> onResult(IllegalStateException(failure))
        generation != serviceGeneration -> onResult(IllegalStateException("stopped"))
        else -> {
          sessionRunning = true
          sessionMedia = spec.media
          session = spec
          onResult(null)
        }
      }
    }
  }

  override fun updateSessionService(spec: ServiceSpec) {
    check(sessionRunning) { "update without a running service" }
    serviceTexts += spec.text
    sessionLog += "update '${spec.text}'"
    session = spec
  }

  override fun stopSessionService() {
    serviceGeneration++
    sessionLog += "stop"
    sessionRunning = false
    sessionMedia = false
    session = null
  }
}

internal class FakeRinger : Ringer {
  var playing: RingKind? = null
  val log = ArrayList<String>()
  /** Appended to each log line, to record other state at that moment. */
  var probe: () -> String = { "" }

  override fun start(kind: RingKind) {
    playing = kind
    log += "start $kind${probe()}"
  }

  override fun stop() {
    playing = null
    log += "stop${probe()}"
  }
}

internal class FakeUi(private val scheduler: CallScheduler) : CallUi {
  var policy = WindowPolicy.NONE
  var pipSupported = true
  var pipFailure: String? = null
  var pipRequests = 0
  /** Caller name of the incoming-call notification on display, or null. */
  var incoming: String? = null
  val incomingLog = ArrayList<String>()

  override fun applyWindowPolicy(policy: WindowPolicy) {
    this.policy = policy
  }

  override fun isPictureInPictureSupported() = pipSupported

  override fun enterPictureInPicture(onResult: (Throwable?) -> Unit) {
    pipRequests++
    val failure = pipFailure
    scheduler.post { onResult(failure?.let { IllegalStateException(it) }) }
  }

  override fun showIncomingCall(callerName: String) {
    incoming = callerName
    incomingLog += "show $callerName"
  }

  override fun clearIncomingCall() {
    incoming = null
    incomingLog += "clear"
  }
}

internal class RecordingOutput : CallOutput {
  val states = ArrayList<CallSnapshot>()
  val notices = ArrayList<CallNotice>()
  val hostsFound = ArrayList<DiscoveredHost>()
  val hostsLost = ArrayList<String>()

  override fun onState(snapshot: CallSnapshot) {
    states += snapshot
  }

  override fun onNotice(notice: CallNotice) {
    notices += notice
  }

  override fun onHostFound(host: DiscoveredHost) {
    hostsFound += host
  }

  override fun onHostLost(serviceName: String) {
    hostsLost += serviceName
  }

  fun kinds(): List<String> = notices.map { it.kind.wire }
}

/** The settled answer of one controller call. */
internal class Captured<T> : Reply<T> {
  var settled = 0
  var value: T? = null
  var code: String? = null
  var message: String? = null

  override fun resolve(value: T) {
    settled++
    this.value = value
  }

  override fun reject(code: String, message: String) {
    settled++
    this.code = code
    this.message = message
  }

  val resolved: Boolean
    get() = settled == 1 && code == null

  override fun toString() = if (code != null) "rejected($code: $message)" else "resolved($value)"
}

/** One phone: a controller with its fakes, attached to the shared network and clock. */
internal class Phone(
  val name: String,
  val address: String,
  network: FakeNetwork,
  private val scheduler: VirtualScheduler,
  timings: CallTimings = CallTimings(),
  seed: Int = name.hashCode(),
) {
  val endpoint = network.endpoint(address)
  val media = FakeMedia(scheduler)
  val device = FakeDevice(scheduler, address)
  val discovery = FakeDiscovery(scheduler)
  val output = RecordingOutput()
  val ringer = FakeRinger()
  val ui = FakeUi(scheduler)
  val controller =
    CallController(
      scheduler,
      endpoint,
      discovery,
      media,
      device,
      output,
      ringer,
      ui,
      timings,
      Random(seed),
      log = { if (VERBOSE) println("${scheduler.now}ms [$name] $it") },
    )

  init {
    endpoint.events =
      object : SignalingEvents {
        override fun connected(id: Int, remoteAddress: String) = controller.onSignalingConnected(id, remoteAddress)

        override fun message(id: Int, line: String) = controller.onSignalingMessage(id, line)

        override fun disconnected(id: Int, reason: String, message: String) =
          controller.onSignalingDisconnected(id, reason, message)
      }
    controller.onNetworkChanged(device.networkState)
    controller.onAudioRoutesChanged(device.initialRoutes)
  }

  /** Delivers a platform event as the engine does (posted), and runs the loop until idle. */
  fun deliver(block: CallController.() -> Unit) {
    scheduler.post { controller.block() }
    scheduler.runUntilIdle()
  }

  val state: CallSnapshot
    get() = controller.snapshot()

  val phase: Phase
    get() = controller.snapshot().phase

  /** Calls a controller method as the module does (posted), and runs the loop until idle. */
  fun <T> call(block: CallController.(Reply<T>) -> Unit): Captured<T> {
    val reply = Captured<T>()
    scheduler.post { controller.block(reply) }
    scheduler.runUntilIdle()
    return reply
  }

  /** Lines this phone sent, decoded, with their `t`. */
  fun sentTypes(): List<String> = endpoint.sent.map { org.json.JSONObject(it).getString("t") }

  fun sentMessages(): List<SignalMessage> = endpoint.sent.mapNotNull { SignalCodec.decode(it) }

  companion object {
    var VERBOSE = false
  }
}

/** A peer that speaks raw lines (for malformed or foreign messages). */
internal class RawPeer(network: FakeNetwork, address: String) : SignalingEvents {
  val endpoint = network.endpoint(address).also { it.events = this }
  val received = ArrayList<String>()
  val events = ArrayList<String>()
  var connectionId: Int? = null

  override fun connected(id: Int, remoteAddress: String) {
    connectionId = id
    events += "connected"
  }

  override fun message(id: Int, line: String) {
    received += line
  }

  override fun disconnected(id: Int, reason: String, message: String) {
    if (id == connectionId) connectionId = null
    events += "disconnected:$reason"
  }

  fun send(line: String) {
    endpoint.send(connectionId ?: error("not connected"), line)
  }
}
