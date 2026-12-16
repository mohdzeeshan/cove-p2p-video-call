package com.localcall.call

import kotlin.random.Random
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
  @Test
  fun everyMessageRoundTrips() {
    val messages =
      listOf(
        SignalMessage.Join(2, "ABC234", "Bob \"the\" builder\n", "0123456789abcdef", resume = true),
        SignalMessage.Joined(2, "Alice", "ABC234", callActive = true),
        SignalMessage.JoinRejected(RejectReason.ROOM),
        SignalMessage.JoinRejected(RejectReason.VERSION),
        SignalMessage.JoinRejected(RejectReason.BUSY),
        SignalMessage.Busy,
        SignalMessage.CallRequest,
        SignalMessage.CallCancel,
        SignalMessage.CallAccept,
        SignalMessage.CallReject,
        SignalMessage.Offer("v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\n", restart = true),
        SignalMessage.Answer("v=0\r\n"),
        SignalMessage.Ice(IceCandidateInfo("candidate:1 1 udp 2122260223 192.168.1.10 50000 typ host", "0", 0)),
        SignalMessage.Ice(IceCandidateInfo("candidate:2", null, 1)),
        SignalMessage.RestartRequest,
        SignalMessage.Media(mic = false, camera = true),
        SignalMessage.CallEnd,
        SignalMessage.Leave,
      )
    for (message in messages) {
      val line = SignalCodec.encode(message)
      assertFalse("raw newline in $line", line.contains('\n') || line.contains('\r'))
      assertEquals(message, SignalCodec.decode(line))
    }
  }

  @Test
  fun wireNamesMatchTheDocument() {
    val types =
      listOf(
        SignalMessage.Join(2, "R", "n", "s", false) to "join",
        SignalMessage.Joined(2, "n", "R", false) to "joined",
        SignalMessage.JoinRejected(RejectReason.ROOM) to "join-rejected",
        SignalMessage.Busy to "busy",
        SignalMessage.CallRequest to "call-request",
        SignalMessage.CallCancel to "call-cancel",
        SignalMessage.CallAccept to "call-accept",
        SignalMessage.CallReject to "call-reject",
        SignalMessage.Offer("x", false) to "offer",
        SignalMessage.Answer("x") to "answer",
        SignalMessage.Ice(IceCandidateInfo("c", "0", 0)) to "ice",
        SignalMessage.RestartRequest to "restart-request",
        SignalMessage.Media(true, true) to "media",
        SignalMessage.CallEnd to "call-end",
        SignalMessage.Leave to "leave",
      )
    for ((message, t) in types) assertEquals(t, JSONObject(SignalCodec.encode(message)).getString("t"))
    val join = JSONObject(SignalCodec.encode(SignalMessage.Join(2, "R", "n", "s", true)))
    assertEquals(setOf("t", "v", "roomId", "name", "sessionId", "resume"), join.keys().asSequence().toSet())
    val ice = JSONObject(SignalCodec.encode(SignalMessage.Ice(IceCandidateInfo("c", "0", 0))))
    assertEquals(setOf("t", "candidate", "sdpMid", "sdpMLineIndex"), ice.keys().asSequence().toSet())
  }

  @Test
  fun malformedAndUnknownLinesAreIgnored() {
    val bad =
      listOf(
        "",
        "#",
        "not json",
        "[]",
        """{"t":"nope"}""",
        """{"t":"join","v":2,"roomId":"R"}""", // no sessionId
        """{"t":"join","v":"2","roomId":"R","sessionId":"s"}""", // v must be a number
        """{"t":"offer"}""",
        """{"t":"answer","sdp":5}""",
        """{"t":"ice","sdpMid":"0"}""",
        """{"t":"join-rejected","reason":"other"}""",
        """{"t":"joined"}""",
      )
    for (line in bad) assertNull(line, SignalCodec.decode(line))
  }

  @Test
  fun optionalFieldsGetDefaults() {
    assertEquals(SignalMessage.Offer("x", restart = false), SignalCodec.decode("""{"t":"offer","sdp":"x"}"""))
    assertEquals(
      SignalMessage.Join(2, "", "", "s", resume = false),
      SignalCodec.decode("""{"t":"join","v":2,"sessionId":"s"}"""),
    )
    assertEquals(
      SignalMessage.Ice(IceCandidateInfo("c", null, 0)),
      SignalCodec.decode("""{"t":"ice","candidate":"c","sdpMid":null}"""),
    )
    // Extra fields from a newer peer are ignored.
    assertEquals(SignalMessage.CallEnd, SignalCodec.decode("""{"t":"call-end","reason":"x"}"""))
  }

  @Test
  fun roomIdsUseTheUnambiguousAlphabet() {
    val random = Random(42)
    repeat(1_000) {
      val id = RoomIds.generate(random)
      assertEquals(6, id.length)
      assertTrue(id, id.all { it in RoomIds.ALPHABET })
    }
    assertEquals(32, RoomIds.ALPHABET.length)
    assertFalse(RoomIds.ALPHABET.any { it in "IO01" })
    assertEquals("ABC234", RoomIds.normalize("  abc234 "))
    assertTrue(RoomIds.newSessionId(random).matches(Regex("[0-9a-f]{16}")))
  }
}
