# Cove signaling protocol (v2)

Signaling runs between the two phones only. The Host runs the server; nothing
leaves the local network and no STUN/TURN server is used (host ICE candidates
only).

## Transport

- One TCP connection, opened by the Client to the Host's server
  (preferred port 47800, otherwise any free port; the real port is advertised
  through NSD and shown on the Host's screen).
- UTF-8, one JSON object per line (`\n` terminated). A line longer than
  1 MiB closes the connection. A line that is not valid JSON, has an unknown
  `t`, or lacks a required field is ignored.
- Heartbeat: each side writes a line containing only `#` every 2 s. 6 s
  without any bytes means the peer is gone. Heartbeat lines are never passed
  on as messages.
- Timeouts: TCP connect 5 s. After connecting, the Client waits 8 s for
  `joined` and the Host waits 8 s for `join`, then the connection is dropped.
- The Host serves one Client at a time. A second device gets `{"t":"busy"}`
  and is closed. A new connection from the address of the current Client
  replaces the old socket (that is a reconnect, not a second device). While a
  dropped Client's reconnect window is open its slot stays reserved for its
  `sessionId`: a `join` with another `sessionId` is answered
  `join-rejected` with reason `busy`.
- Before `join` the Host accepts no other message.

## Discovery

- NSD (mDNS/DNS-SD) service type `_cove._tcp`, service name = the Host's
  display name (the system may rename it on a conflict; the final name is
  what the Client sees), TXT record `room=<roomId>`, `v=2`. The Client resolves
  an IPv4 address and ignores its own advertisement.
- Manual fallback: the Client types the IP, port and room id shown on the
  Host's screen.

## Messages

Every message has a type `t`. Fields not listed are absent.

| `t` | Direction | Fields | Meaning |
|---|---|---|---|
| `join` | C -> H | `v`, `roomId`, `name`, `sessionId`, `resume` | Ask to enter the room. `sessionId` is random per connection attempt series and repeated with `resume: true` on a reconnect. |
| `joined` | H -> C | `v`, `name`, `roomId`, `callActive` | Accepted. `callActive` tells a resuming client whether the host still holds the call. |
| `join-rejected` | H -> C | `reason`: `room` \| `version` \| `busy` | Refused; the Host closes the socket afterwards. `room` is compared case-insensitively. |
| `busy` | H -> C | | Sent by the transport itself to a second device. |
| `call-request` | C -> H | | Client rings the Host. |
| `call-cancel` | C -> H | | Client gave up before an answer. It carries no reason: the Host treats one that arrives 44 s or more after the ring started as "unanswered", otherwise as "cancelled". |
| `call-accept` | H -> C | | Host accepted. The Host then sends `media` and the offer. |
| `call-reject` | H -> C | | Host declined. Both stay in the room. |
| `offer` | H -> C | `sdp`, `restart` | SDP offer. `restart: true` is an ICE restart on the existing peer connection. |
| `answer` | C -> H | `sdp` | SDP answer. |
| `ice` | both | `candidate`, `sdpMid`, `sdpMLineIndex` | Trickle ICE candidate. `sdpMid` may be JSON `null`. Candidates are held back until the SDP they belong to has been sent. |
| `restart-request` | C -> H | | Client's ICE failed while the socket is still up; asks for an ICE-restart offer. Repeated every 6 s until ICE recovers. The Host honours it when an accepted call exists and no offer is outstanding. |
| `media` | both | `mic`, `camera` | Sender's microphone/camera on-off state, for the peer's UI. `mic` is also `false` while the sender's audio is interrupted by another app. Sent after `call-request`, after accept, and on every change. |
| `call-end` | both | | Call terminated on purpose, or the sender holds no call that the other side still has. Both return to the room. |
| `leave` | both | | Leaving the room on purpose (Client disconnects, or Host stops its server). No reconnect. Preceded by `call-end` when a call exists. |

The Host always creates the offer (first offer and every ICE restart), so
offer glare cannot happen. A Client that receives an `offer` while it has no
call (it cancelled as the Host accepted) answers `call-end`.

## Flows

### Connect and join

```
Client                              Host
  | --- TCP connect -----------------> |
  | --- join{roomId,name,sessionId} -> |   check version, room id, free slot
  | <-- joined{name,roomId} ---------- |   both: phase "joined"
```

### Call, accepted

```
  | --- call-request ----------------> |   Host: incoming-call screen
  | <-- call-accept ------------------ |   Host tapped Accept
  | <-- offer{sdp} ------------------- |
  | --- answer{sdp} -----------------> |
  | <-- ice / ice --> (trickle)        |
  |        ===== media (SRTP, direct) ===== |   both: phase "inCall"
  | --- call-end ---- or ---- call-end | either side; both back to "joined"
```

### Call, rejected / cancelled / unanswered

```
  | --- call-request ----------------> |
  | <-- call-reject ------------------ |   Client: "call-rejected", both "joined"

  | --- call-request ----------------> |
  | --- call-cancel -----------------> |   Host: "call-cancelled", both "joined"

  (no answer for 45 s: the Client sends call-cancel and the Host's own 45 s timer
   fires too; both show "call-unanswered")
```

### Unexpected disconnection and reconnection

Trigger: socket closed without `leave` (peer vanished, heartbeat timeout, IO
error), or ICE `failed`, or ICE `disconnected` for more than 4 s, or no media
connection 30 s after `call-accept`, or the device lost its network (the socket
is then closed at once rather than after the heartbeat timeout). Both go to
`reconnecting` and start one 30 s window. A call that is still ringing does not
survive the drop; an accepted call does. The Host cannot dial: it keeps
serving and waits for the Client's `join{resume:true}`.

```
Socket lost:
  Client: rediscover the Host (NSD room id, else service name; address/port
          may have changed), else retry the last known address;
          backoff 0.5, 1, 2, 4 s (then stays at 4 s); a Host that answers
          busy (it has not noticed the old socket yet) is retried after 1.5 s
  | --- TCP connect -----------------> |
  | --- join{sessionId, resume:true} -> |
  | <-- joined{callActive} ----------- |
  | <-- media, offer{restart:true} --- |   only if the Host holds an accepted call
  | --- answer ----------------------> |   media resumes on the same peer connection

Socket still up, only ICE failed:
  | --- restart-request -------------> |   repeated every 6 s
  | <-- offer{restart:true} ---------- |   (or the Host offers on its own)
  | --- answer ----------------------> |
```

If the window expires and the socket is down: the Client returns to `idle`,
the Host to `hosting` (slot free again), both with a `connection-lost` notice,
and all call resources are released. If the socket is up and only the media
could not be restored, the call ends with `call-end` and a `call-failed`
notice, and both stay in the room.

If the two sides disagree about the call after a resume: a Client that has no
call answers the Host's `joined{callActive:true}` or restart offer with
`call-end`, and the Host ends its call; a Client that has a call while the
Host answers `joined{callActive:false}` ends it locally.
