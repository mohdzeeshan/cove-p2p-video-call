package com.localcall.call

/** Values of `CallSnapshot.phase` (src/specs/NativeCoveCall.ts documents each). */
internal enum class Phase(val wire: String) {
  IDLE("idle"),
  HOSTING("hosting"),
  CONNECTING("connecting"),
  JOINED("joined"),
  OUTGOING("outgoing"),
  INCOMING("incoming"),
  NEGOTIATING("negotiating"),
  IN_CALL("inCall"),
  RECONNECTING("reconnecting"),
}

internal enum class Role(val wire: String) {
  NONE(""),
  HOST("host"),
  CLIENT("client"),
}

internal enum class Facing(val wire: String) {
  FRONT("front"),
  BACK("back");

  fun flipped(): Facing = if (this == FRONT) BACK else FRONT
}

/**
 * Where call audio plays (`CallSnapshot.audioRoute`). Declaration order is the display order of
 * `availableAudioRoutes`.
 */
internal enum class AudioRoute(val wire: String) {
  SPEAKER("speaker"),
  EARPIECE("earpiece"),
  WIRED("wired"),
  BLUETOOTH("bluetooth");

  companion object {
    fun fromWire(value: String): AudioRoute? = entries.firstOrNull { it.wire == value }
  }
}

internal enum class NoticeKind(val wire: String) {
  CALL_REJECTED("call-rejected"),
  CALL_CANCELLED("call-cancelled"),
  CALL_UNANSWERED("call-unanswered"),
  CALL_ENDED_LOCAL("call-ended-local"),
  CALL_ENDED_REMOTE("call-ended-remote"),
  CALL_FAILED("call-failed"),
  PEER_JOINED("peer-joined"),
  PEER_LEFT("peer-left"),
  SERVER_STOPPED("server-stopped"),
  CONNECTION_LOST("connection-lost"),
  RECONNECTED("reconnected"),
  AUDIO_INTERRUPTED("audio-interrupted"),
  AUDIO_RESUMED("audio-resumed"),
  ERROR("error"),
}

/** Promise rejection codes of the CoveCall module. */
internal object ErrorCodes {
  const val STATE = "E_STATE"
  const val PERMISSION = "E_PERMISSION"
  const val IO = "E_IO"
  const val NSD = "E_NSD"
  const val CONNECT = "E_CONNECT"
  const val ROOM = "E_ROOM"
  const val BUSY = "E_BUSY"
  const val VERSION = "E_VERSION"
  /** Not in the spec's lists: only when the WebRTC engine itself fails (native init, camera switch). */
  const val MEDIA = "E_MEDIA"
}

/** Mirror of the TS `CallSnapshot`. Immutable: a new one is published on every change. */
internal data class CallSnapshot(
  val role: Role,
  val phase: Phase,
  val roomId: String,
  val serviceName: String,
  val localAddress: String,
  val port: Int,
  val peerName: String,
  val peerAddress: String,
  val micEnabled: Boolean,
  val cameraEnabled: Boolean,
  val speakerOn: Boolean,
  val facing: Facing,
  val hasLocalVideo: Boolean,
  val hasRemoteVideo: Boolean,
  val remoteCameraEnabled: Boolean,
  val remoteMicEnabled: Boolean,
  val audioInterrupted: Boolean,
  val networkAvailable: Boolean,
  val callActive: Boolean,
  val callStartedAtMs: Long,
  val audioRoute: AudioRoute,
  /** In display order (see [AudioRoute]). */
  val availableAudioRoutes: List<AudioRoute>,
  val pictureInPicture: Boolean,
)

internal data class CallNotice(val kind: NoticeKind, val message: String, val durationMs: Long = 0)

internal data class ServerInfo(val roomId: String, val serviceName: String, val address: String, val port: Int)

internal data class DiscoveredHost(
  val serviceName: String,
  val address: String,
  val port: Int,
  /** From the TXT record; '' when the host published none or the platform did not deliver it. */
  val roomId: String,
)

internal data class NetworkState(val available: Boolean, val address: String) {
  companion object {
    val NONE = NetworkState(false, "")
  }
}

/** The answer to one module call. Implementations settle at most once. */
internal interface Reply<in T> {
  fun resolve(value: T)

  fun reject(code: String, message: String)
}
