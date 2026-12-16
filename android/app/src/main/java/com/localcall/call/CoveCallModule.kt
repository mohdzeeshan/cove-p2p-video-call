package com.localcall.call

import android.util.Log
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.LifecycleEventListener
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.WritableMap
import com.facebook.react.module.annotations.ReactModule
import com.localcall.call.platform.CoveCallEngine
import com.localcall.specs.NativeCoveCallSpec
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The CoveCall TurboModule (src/specs/NativeCoveCall.ts). A thin adapter: every method is posted
 * to the [CoveCallEngine]'s thread and answered from there; state and notices come back as
 * events. Holds no state of its own besides the engine.
 */
@ReactModule(name = CoveCallModule.NAME)
internal class CoveCallModule(context: ReactApplicationContext) :
  NativeCoveCallSpec(context), LifecycleEventListener {
  // Set before teardown starts: the final shutdown must not emit into a JS runtime that is going away.
  @Volatile private var invalidated = false

  private val output =
    object : CallOutput {
      override fun onState(snapshot: CallSnapshot) = emit { emitOnStateChanged(snapshot.toMap()) }

      override fun onNotice(notice: CallNotice) =
        emit {
          emitOnNotice(
            Arguments.createMap().apply {
              putString("kind", notice.kind.wire)
              putString("message", notice.message)
              putDouble("durationMs", notice.durationMs.toDouble())
            }
          )
        }

      override fun onHostFound(host: DiscoveredHost) =
        emit {
          emitOnHostFound(
            Arguments.createMap().apply {
              putString("serviceName", host.serviceName)
              putString("address", host.address)
              putInt("port", host.port)
              putString("roomId", host.roomId)
            }
          )
        }

      override fun onHostLost(serviceName: String) =
        emit { emitOnHostLost(Arguments.createMap().apply { putString("serviceName", serviceName) }) }
    }

  private val engine = CoveCallEngine(context, output)

  init {
    context.addLifecycleEventListener(this)
  }

  // ---- Host ----------------------------------------------------------------------------------

  override fun startLocalServer(displayName: String, promise: Promise) =
    engine.run(reply<ServerInfo>(promise) { it.toMap() }) { startLocalServer(displayName, it) }

  override fun stopLocalServer(promise: Promise) = engine.run(unitReply(promise)) { stopLocalServer(it) }

  override fun acceptCall(promise: Promise) = engine.run(unitReply(promise)) { acceptCall(it) }

  override fun rejectCall(promise: Promise) = engine.run(unitReply(promise)) { rejectCall(it) }

  // ---- Client --------------------------------------------------------------------------------

  override fun startDiscovery(promise: Promise) = engine.run(unitReply(promise)) { startDiscovery(it) }

  override fun stopDiscovery(promise: Promise) = engine.run(unitReply(promise)) { stopDiscovery(it) }

  override fun connectToHost(ip: String, port: Double, roomId: String, displayName: String, promise: Promise) {
    // Int32 in the spec, but a JS number arrives as a double; reject garbage instead of truncating.
    val portNumber = if (port % 1.0 == 0.0 && port in 1.0..65535.0) port.toInt() else -1
    engine.run(unitReply(promise)) { connectToHost(ip, portNumber, roomId, displayName, it) }
  }

  override fun disconnectFromHost(promise: Promise) = engine.run(unitReply(promise)) { disconnectFromHost(it) }

  override fun startVideoCall(promise: Promise) = engine.run(unitReply(promise)) { startVideoCall(it) }

  // ---- Call controls -------------------------------------------------------------------------

  override fun endCall(promise: Promise) = engine.run(unitReply(promise)) { endCall(it) }

  override fun switchCamera(promise: Promise) = engine.run(reply<String>(promise) { it }) { switchCamera(it) }

  override fun toggleMicrophone(promise: Promise) =
    engine.run(reply<Boolean>(promise) { it }) { toggleMicrophone(it) }

  override fun toggleCamera(promise: Promise) = engine.run(reply<Boolean>(promise) { it }) { toggleCamera(it) }

  override fun setSpeakerOn(enabled: Boolean, promise: Promise) =
    engine.run(unitReply(promise)) { setSpeakerOn(enabled, it) }

  override fun setAudioRoute(route: String, promise: Promise) =
    engine.run(unitReply(promise)) { setAudioRoute(route, it) }

  override fun enterPictureInPicture(promise: Promise) =
    engine.run(unitReply(promise)) { enterPictureInPicture(it) }

  // ---- Common --------------------------------------------------------------------------------

  override fun getState(promise: Promise) = engine.run(reply<CallSnapshot>(promise) { it.toMap() }) { getState(it) }

  override fun shutdown(promise: Promise) = engine.run(unitReply(promise)) { shutdown(it) }

  // ---- Lifecycle -----------------------------------------------------------------------------

  override fun onHostResume() = engine.onAppForeground(true)

  override fun onHostPause() = engine.onAppForeground(false)

  override fun onHostDestroy() = engine.onAppForeground(false)

  /** JS reload or app teardown: same release as shutdown(), without events, then stop threads. */
  override fun invalidate() {
    invalidated = true
    reactApplicationContext.removeLifecycleEventListener(this)
    engine.release()
    super.invalidate()
  }

  // ---- Helpers -------------------------------------------------------------------------------

  private inline fun emit(block: () -> Unit) {
    if (invalidated) return
    try {
      block()
    } catch (e: RuntimeException) {
      // Never let an emitter problem propagate into the call thread.
      Log.w(TAG, "Dropping a CoveCall event", e)
    }
  }

  /** Settles [promise] at most once; [convert] turns the value into what the bridge accepts. */
  private class PromiseReply<T>(private val promise: Promise, private val convert: (T) -> Any?) : Reply<T> {
    private val settled = AtomicBoolean(false)

    override fun resolve(value: T) {
      if (settled.compareAndSet(false, true)) promise.resolve(convert(value))
    }

    override fun reject(code: String, message: String) {
      if (settled.compareAndSet(false, true)) promise.reject(code, message)
    }
  }

  private fun <T> reply(promise: Promise, convert: (T) -> Any?): Reply<T> = PromiseReply(promise, convert)

  private fun unitReply(promise: Promise): Reply<Unit> = PromiseReply(promise) { null }

  private fun CallSnapshot.toMap(): WritableMap =
    Arguments.createMap().apply {
      putString("role", role.wire)
      putString("phase", phase.wire)
      putString("roomId", roomId)
      putString("serviceName", serviceName)
      putString("localAddress", localAddress)
      putInt("port", port)
      putString("peerName", peerName)
      putString("peerAddress", peerAddress)
      putBoolean("micEnabled", micEnabled)
      putBoolean("cameraEnabled", cameraEnabled)
      putBoolean("speakerOn", speakerOn)
      putString("facing", facing.wire)
      putBoolean("hasLocalVideo", hasLocalVideo)
      putBoolean("hasRemoteVideo", hasRemoteVideo)
      putBoolean("remoteCameraEnabled", remoteCameraEnabled)
      putBoolean("remoteMicEnabled", remoteMicEnabled)
      putBoolean("audioInterrupted", audioInterrupted)
      putBoolean("networkAvailable", networkAvailable)
      putBoolean("callActive", callActive)
      putDouble("callStartedAtMs", callStartedAtMs.toDouble())
      putString("audioRoute", audioRoute.wire)
      putArray(
        "availableAudioRoutes",
        Arguments.createArray().apply { availableAudioRoutes.forEach { pushString(it.wire) } },
      )
      putBoolean("pictureInPicture", pictureInPicture)
    }

  private fun ServerInfo.toMap(): WritableMap =
    Arguments.createMap().apply {
      putString("roomId", roomId)
      putString("serviceName", serviceName)
      putString("address", address)
      putInt("port", port)
    }

  companion object {
    const val NAME = NativeCoveCallSpec.NAME
    private const val TAG = "CoveCall"
  }
}
