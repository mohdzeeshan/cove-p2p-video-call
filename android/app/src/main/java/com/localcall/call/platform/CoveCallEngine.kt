package com.localcall.call.platform

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.localcall.call.AudioFocusChange
import com.localcall.call.AudioRoute
import com.localcall.call.CallController
import com.localcall.call.CallOutput
import com.localcall.call.CallNotice
import com.localcall.call.CallScheduler
import com.localcall.call.CallSnapshot
import com.localcall.call.CallUi
import com.localcall.call.Cancellable
import com.localcall.call.ConnectOutcome
import com.localcall.call.DeviceServices
import com.localcall.call.DiscoveredHost
import com.localcall.call.DiscoveryPort
import com.localcall.call.ErrorCodes
import com.localcall.call.NetworkState
import com.localcall.call.Reply
import com.localcall.call.ServiceSpec
import com.localcall.call.SignalingPort
import com.localcall.call.WindowPolicy
import com.localcall.call.webrtc.WebRtcMediaEngine
import com.localcall.localpeer.CallAudioController
import com.localcall.localpeer.CallRinger
import com.localcall.localpeer.CallServiceBridge
import com.localcall.localpeer.CallServiceController
import com.localcall.localpeer.ConnectResult
import com.localcall.localpeer.ControlLoop
import com.localcall.localpeer.DisconnectReason
import com.localcall.localpeer.LocalNetworkAccess
import com.localcall.localpeer.NetworkMonitor
import com.localcall.localpeer.NetworkSnapshot
import com.localcall.localpeer.NsdController
import com.localcall.localpeer.SignalingTransport
import java.io.IOException
import java.net.InetAddress
import java.net.Socket

/**
 * Wires the [CallController] to Android: the signaling socket, NSD, the network monitor, call
 * audio and routes, ring sounds, the session foreground service, the incoming-call notification,
 * the activity window (via [CallActivityBridge]) and WebRTC. One instance per CoveCall module.
 *
 * Threads: the controller and every adapter below run on one [ControlLoop] ("Cove-call").
 * Everything that arrives from another thread (module calls, socket events, connect results,
 * service answers, media events) is posted there first, so the controller never runs
 * re-entrantly and needs no locks.
 */
internal class CoveCallEngine(context: Context, events: CallOutput) {
  private val appContext = context.applicationContext
  private val loop = ControlLoop("Cove-call")
  private val debugLogging = (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
  private val output: CallOutput = if (debugLogging) LoggingOutput(events) else events

  // Posted even though the monitor runs on the loop: it also reports from inside
  // device.network(), i.e. in the middle of a controller command.
  private val monitor =
    NetworkMonitor(appContext, loop) { _, current -> post { controller.onNetworkChanged(current.toState()) } }

  private val transport =
    SignalingTransport(
      listener =
        object : SignalingTransport.Listener {
          override fun onConnected(connectionId: Int, remoteAddress: String) =
            post { controller.onSignalingConnected(connectionId, remoteAddress) }

          override fun onMessage(connectionId: Int, data: String) =
            post { controller.onSignalingMessage(connectionId, data) }

          override fun onDisconnected(connectionId: Int, reason: DisconnectReason, message: String) =
            post { controller.onSignalingDisconnected(connectionId, reason.wire, message) }
        },
      config = SignalingTransport.Config(preferredPort = PREFERRED_PORT),
      prepareClientSocket = ::bindToLan,
      describeError = { LocalNetworkAccess.describe(appContext, it) },
    )

  private val nsd =
    NsdController(
      appContext,
      loop,
      object : NsdController.Listener {
        override fun onHostFound(serviceName: String, address: String, port: Int, roomId: String) =
          post { controller.onHostFound(DiscoveredHost(serviceName, address, port, roomId)) }

        override fun onHostLost(serviceName: String) = post { controller.onHostLost(serviceName) }
      },
    )

  private val audio =
    CallAudioController(
      appContext,
      loop.asExecutor,
      onFocusChange = { controller.onAudioFocusChanged(it) },
      onRoutesChanged = { controller.onAudioRoutesChanged(it) },
    )
  private val service = CallServiceController(appContext, loop)
  private val ringer = CallRinger(appContext)
  private val incoming = IncomingCallNotifier(appContext)
  private val media = WebRtcMediaEngine(appContext, deliver = { post(it) })

  private val scheduler =
    object : CallScheduler {
      override fun post(task: () -> Unit) = this@CoveCallEngine.post(task)

      override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
        val future = loop.schedule(delayMs, task)
        return Cancellable { future?.cancel(false) }
      }

      override fun monotonicMs(): Long = SystemClock.elapsedRealtime()

      override fun wallClockMs(): Long = System.currentTimeMillis()
    }

  private val signaling =
    object : SignalingPort {
      override fun startServer(): Int = transport.startServer()

      override fun stopServer() = transport.stopServer()

      override fun connect(host: String, port: Int, onResult: (ConnectOutcome) -> Unit) =
        transport.connect(host, port) { result ->
          val outcome =
            when (result) {
              ConnectResult.Connected -> ConnectOutcome.Connected
              ConnectResult.AlreadyConnected -> ConnectOutcome.AlreadyConnected
              is ConnectResult.Failed -> ConnectOutcome.Failed(result.message)
            }
          post { onResult(outcome) }
        }

      override fun send(connectionId: Int, line: String) = transport.send(line, connectionId)

      override fun close(connectionId: Int?) = transport.disconnect(connectionId = connectionId)
    }

  private val discovery =
    object : DiscoveryPort {
      override fun advertise(
        name: String,
        port: Int,
        attributes: Map<String, String>,
        onResult: (Result<String>) -> Unit,
      ) = nsd.register(name, port, attributes) { result -> post { onResult(result) } }

      override fun stopAdvertising() = nsd.unregister()

      override fun startBrowsing(onResult: (Throwable?) -> Unit) =
        nsd.startDiscovery { failure -> post { onResult(failure) } }

      override fun stopBrowsing() = nsd.stopDiscovery()
    }

  private val device =
    object : DeviceServices {
      override fun hasCallPermissions(): Boolean =
        granted(Manifest.permission.CAMERA) && granted(Manifest.permission.RECORD_AUDIO)

      override fun isLocalNetworkPermissionDenied(): Boolean = LocalNetworkAccess.isDenied(appContext)

      override fun defaultDisplayName(): String {
        val deviceName =
          if (Build.VERSION.SDK_INT >= 25) {
            try {
              Settings.Global.getString(appContext.contentResolver, Settings.Global.DEVICE_NAME)
            } catch (e: RuntimeException) {
              null
            }
          } else {
            null
          }
        return deviceName?.takeIf { it.isNotBlank() } ?: Build.MODEL.orEmpty()
      }

      override fun network(): NetworkState = monitor.current().toState()

      override fun startCallAudio(route: AudioRoute): Boolean = audio.setInCall(true, route)

      override fun stopCallAudio() {
        audio.setInCall(false)
      }

      override fun setAudioRoute(route: AudioRoute) = audio.setRoute(route)

      override fun requestAudioFocusAgain(): Boolean = audio.requestFocusAgain()

      override fun refreshCallAudio() = audio.reassert()

      override fun startSessionService(spec: ServiceSpec, onResult: (Throwable?) -> Unit) =
        service.start(spec) { error -> post { onResult(error) } }

      override fun updateSessionService(spec: ServiceSpec) = service.update(spec)

      override fun stopSessionService() = service.stop()
    }

  private val ui =
    object : CallUi {
      override fun applyWindowPolicy(policy: WindowPolicy) = CallActivityBridge.setPolicy(policy)

      override fun isPictureInPictureSupported(): Boolean = CallActivityBridge.isSupported(appContext)

      override fun enterPictureInPicture(onResult: (Throwable?) -> Unit) =
        CallActivityBridge.enterPictureInPicture { error -> post { onResult(error) } }

      override fun showIncomingCall(callerName: String) = incoming.show(callerName)

      override fun clearIncomingCall() = incoming.clear()
    }

  private val activityListener =
    object : CallActivityBridge.Listener {
      override fun onPictureInPictureChanged(active: Boolean) = post { controller.onPictureInPictureChanged(active) }

      override fun onAnswerRequested() = post { controller.answerFromNotification() }
    }

  private val controller: CallController =
    CallController(
      scheduler = scheduler,
      signaling = signaling,
      discovery = discovery,
      media = media,
      device = device,
      output = output,
      ringer = ringer,
      ui = ui,
      log = { if (debugLogging) Log.i(TAG, it) },
    )

  // Swiping the app away from recents (the session service is running whenever a room exists):
  // end the session as if the user had left, so the peer gets leave / call-end.
  private val onTaskRemoved: () -> Unit = { post { controller.shutdownNow() } }

  init {
    // A ring notification left behind by a process that died while ringing has no call behind it.
    incoming.clear()
    CallServiceBridge.setTaskRemovedListener(onTaskRemoved)
    CallActivityBridge.setListener(activityListener)
    post { controller.onNetworkChanged(monitor.current().toState()) }
    audio.startMonitoring() // reports the present output devices to the controller
    active = this
  }

  /** Runs [action] on the controller's thread; rejects if the engine is gone. */
  fun <T> run(reply: Reply<T>, action: CallController.(Reply<T>) -> Unit) {
    if (!loop.post { controller.action(reply) }) reply.reject(ErrorCodes.STATE, "The call engine has shut down")
  }

  fun onAppForeground(foreground: Boolean) = post { controller.onAppForeground(foreground) }

  /** A notification or picture-in-picture button ([CallActionReceiver]). */
  fun onUserAction(action: String) {
    val reply = ActionReply<Unit>(action)
    when (action) {
      CallActionReceiver.ACTION_DECLINE -> run(reply) { rejectCall(it) }
      CallActionReceiver.ACTION_END_CALL -> run(reply) { endCall(it) }
      CallActionReceiver.ACTION_STOP_SESSION -> run(reply) { shutdown(it) }
      CallActionReceiver.ACTION_TOGGLE_MIC -> run(ActionReply<Boolean>(action)) { toggleMicrophone(it) }
      else -> Log.w(TAG, "Unknown action $action")
    }
  }

  /** The button's outcome only matters for the log: the state change reaches JS as a snapshot. */
  private class ActionReply<T>(private val action: String) : Reply<T> {
    override fun resolve(value: T) {
      Log.i(TAG, "$action done")
    }

    override fun reject(code: String, message: String) {
      Log.i(TAG, "$action ignored: $code $message")
    }
  }

  /** Debug builds only: the current snapshot, for logs. Must not be called on the loop. */
  internal fun describeState(onResult: (String) -> Unit) = post { onResult(controller.snapshot().toString()) }

  /** Module teardown: release everything without events, then end the threads. Idempotent. */
  fun release() {
    if (active === this) active = null
    CallServiceBridge.clearTaskRemovedListener(onTaskRemoved)
    CallActivityBridge.clearListener(activityListener)
    val posted =
      loop.post {
        controller.shutdownNow()
        nsd.release()
        monitor.stop()
        audio.release()
        ringer.release()
        incoming.clear()
        CallActivityBridge.setPolicy(WindowPolicy.NONE)
        service.stop()
        transport.release()
        media.release()
        loop.shutdown() // tasks already queued still run
      }
    if (!posted) {
      transport.release()
      media.release()
    }
  }

  private fun post(task: () -> Unit) {
    if (!loop.post(task)) Log.d(TAG, "Call engine is shut down; dropping an event")
  }

  private fun granted(permission: String) =
    ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

  /**
   * With Wi-Fi up but without internet, the default network may be cellular and an unbound socket
   * would try to reach the LAN address over it. Bind to the LAN that contains the address.
   */
  private fun bindToLan(socket: Socket, address: InetAddress) {
    val lan = monitor.networkFor(address) ?: return
    try {
      lan.bindSocket(socket)
    } catch (e: IOException) {
      Log.w(TAG, "Could not bind the socket to $lan: ${e.message}")
    } catch (e: RuntimeException) {
      Log.w(TAG, "Could not bind the socket to $lan: ${e.message}")
    }
  }

  private fun NetworkSnapshot.toState() = NetworkState(available, address)

  /** Debug builds: every snapshot and notice also goes to logcat (tag CoveCall). */
  private class LoggingOutput(private val target: CallOutput) : CallOutput by target {
    override fun onState(snapshot: CallSnapshot) {
      with(snapshot) {
        Log.i(
          TAG,
          "state role=${role.wire.ifEmpty { "-" }} phase=${phase.wire} room=$roomId service='$serviceName' " +
            "local=$localAddress:$port peer='$peerName'@$peerAddress mic=$micEnabled cam=$cameraEnabled " +
            "speaker=$speakerOn facing=${facing.wire} localVideo=$hasLocalVideo remoteVideo=$hasRemoteVideo " +
            "remoteMic=$remoteMicEnabled remoteCam=$remoteCameraEnabled audioInterrupted=$audioInterrupted " +
            "network=$networkAvailable callActive=$callActive startedAt=$callStartedAtMs " +
            "route=${audioRoute.wire} routes=${availableAudioRoutes.joinToString(",") { it.wire }} pip=$pictureInPicture",
        )
      }
      target.onState(snapshot)
    }

    override fun onNotice(notice: CallNotice) {
      Log.i(TAG, "notice ${notice.kind.wire} '${notice.message}' durationMs=${notice.durationMs}")
      target.onNotice(notice)
    }

    override fun onHostFound(host: DiscoveredHost) {
      Log.i(TAG, "hostFound '${host.serviceName}' ${host.address}:${host.port} room=${host.roomId}")
      target.onHostFound(host)
    }
  }

  companion object {
    private const val TAG = "CoveCall"
    const val PREFERRED_PORT = 47800

    /** The live engine, for the debug-build broadcast receiver. */
    @Volatile
    internal var active: CoveCallEngine? = null
      private set
  }
}
