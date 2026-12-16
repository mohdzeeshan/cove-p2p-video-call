package com.localcall.call

import org.json.JSONException
import org.json.JSONObject
import java.security.SecureRandom
import kotlin.random.Random
import kotlin.random.asKotlinRandom

/** Signaling protocol v2 (docs/signaling-protocol.md). One JSON object per line. */
internal const val PROTOCOL_VERSION = 2

internal const val NSD_SERVICE_TYPE = "_cove._tcp"

internal data class IceCandidateInfo(val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int)

internal enum class RejectReason(val wire: String) {
  ROOM("room"),
  VERSION("version"),
  BUSY("busy"),
}

internal sealed interface SignalMessage {
  data class Join(
    val v: Int,
    val roomId: String,
    val name: String,
    val sessionId: String,
    val resume: Boolean,
  ) : SignalMessage

  data class Joined(val v: Int, val name: String, val roomId: String, val callActive: Boolean) :
    SignalMessage

  data class JoinRejected(val reason: RejectReason) : SignalMessage

  /** Written by the host's transport itself to a second device. */
  data object Busy : SignalMessage

  data object CallRequest : SignalMessage

  data object CallCancel : SignalMessage

  data object CallAccept : SignalMessage

  data object CallReject : SignalMessage

  data class Offer(val sdp: String, val restart: Boolean) : SignalMessage

  data class Answer(val sdp: String) : SignalMessage

  data class Ice(val candidate: IceCandidateInfo) : SignalMessage

  data object RestartRequest : SignalMessage

  data class Media(val mic: Boolean, val camera: Boolean) : SignalMessage

  data object CallEnd : SignalMessage

  data object Leave : SignalMessage
}

internal object SignalCodec {
  /** org.json escapes control characters, so an encoded line never contains a raw newline. */
  fun encode(message: SignalMessage): String {
    val o = JSONObject()
    when (message) {
      is SignalMessage.Join ->
        o.put("t", "join")
          .put("v", message.v)
          .put("roomId", message.roomId)
          .put("name", message.name)
          .put("sessionId", message.sessionId)
          .put("resume", message.resume)
      is SignalMessage.Joined ->
        o.put("t", "joined")
          .put("v", message.v)
          .put("name", message.name)
          .put("roomId", message.roomId)
          .put("callActive", message.callActive)
      is SignalMessage.JoinRejected -> o.put("t", "join-rejected").put("reason", message.reason.wire)
      SignalMessage.Busy -> o.put("t", "busy")
      SignalMessage.CallRequest -> o.put("t", "call-request")
      SignalMessage.CallCancel -> o.put("t", "call-cancel")
      SignalMessage.CallAccept -> o.put("t", "call-accept")
      SignalMessage.CallReject -> o.put("t", "call-reject")
      is SignalMessage.Offer -> o.put("t", "offer").put("sdp", message.sdp).put("restart", message.restart)
      is SignalMessage.Answer -> o.put("t", "answer").put("sdp", message.sdp)
      is SignalMessage.Ice ->
        o.put("t", "ice")
          .put("candidate", message.candidate.candidate)
          .put("sdpMid", message.candidate.sdpMid ?: JSONObject.NULL)
          .put("sdpMLineIndex", message.candidate.sdpMLineIndex)
      SignalMessage.RestartRequest -> o.put("t", "restart-request")
      is SignalMessage.Media -> o.put("t", "media").put("mic", message.mic).put("camera", message.camera)
      SignalMessage.CallEnd -> o.put("t", "call-end")
      SignalMessage.Leave -> o.put("t", "leave")
    }
    return o.toString()
  }

  /** Parses and validates one line; null for anything malformed or unknown (never throws). */
  fun decode(line: String): SignalMessage? {
    val o =
      try {
        JSONObject(line)
      } catch (_: JSONException) {
        return null
      }
    return when (o.optString("t")) {
      "join" -> {
        val v = o.intOrNull("v") ?: return null
        val sessionId = o.stringOrNull("sessionId")?.takeIf { it.isNotEmpty() } ?: return null
        SignalMessage.Join(
          v = v,
          roomId = o.stringOrNull("roomId").orEmpty(),
          name = o.stringOrNull("name").orEmpty(),
          sessionId = sessionId,
          resume = o.optBoolean("resume", false),
        )
      }
      "joined" ->
        SignalMessage.Joined(
          v = o.intOrNull("v") ?: return null,
          name = o.stringOrNull("name").orEmpty(),
          roomId = o.stringOrNull("roomId").orEmpty(),
          callActive = o.optBoolean("callActive", false),
        )
      "join-rejected" -> {
        val reason = RejectReason.entries.firstOrNull { it.wire == o.optString("reason") } ?: return null
        SignalMessage.JoinRejected(reason)
      }
      "busy" -> SignalMessage.Busy
      "call-request" -> SignalMessage.CallRequest
      "call-cancel" -> SignalMessage.CallCancel
      "call-accept" -> SignalMessage.CallAccept
      "call-reject" -> SignalMessage.CallReject
      "offer" ->
        SignalMessage.Offer(o.stringOrNull("sdp") ?: return null, o.optBoolean("restart", false))
      "answer" -> SignalMessage.Answer(o.stringOrNull("sdp") ?: return null)
      "ice" -> {
        val candidate = o.stringOrNull("candidate") ?: return null
        SignalMessage.Ice(
          IceCandidateInfo(candidate, o.stringOrNull("sdpMid"), o.intOrNull("sdpMLineIndex") ?: 0)
        )
      }
      "restart-request" -> SignalMessage.RestartRequest
      "media" -> SignalMessage.Media(o.optBoolean("mic", true), o.optBoolean("camera", true))
      "call-end" -> SignalMessage.CallEnd
      "leave" -> SignalMessage.Leave
      else -> null
    }
  }

  private fun JSONObject.stringOrNull(key: String): String? =
    if (isNull(key)) null else opt(key) as? String

  private fun JSONObject.intOrNull(key: String): Int? = (opt(key) as? Number)?.toInt()
}

/** Room ids: 6 characters from an alphabet without lookalikes (no I, O, 0, 1). */
internal object RoomIds {
  const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
  const val LENGTH = 6

  fun generate(random: Random = secureRandom): String =
    buildString(LENGTH) { repeat(LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }

  /** Room ids compare case-insensitively; whitespace around a typed id is ignored. */
  fun normalize(value: String): String = value.trim().uppercase()

  /** Random per connection-attempt series; identifies the client across a resume. */
  fun newSessionId(random: Random = secureRandom): String =
    buildString { repeat(16) { append("0123456789abcdef"[random.nextInt(16)]) } }

  private val secureRandom: Random = SecureRandom().asKotlinRandom()
}
