# Architecture

Cove is a React Native UI on top of a native Kotlin call engine. This document describes the components, threads, state machine and message flows, and explains the main decisions and their alternatives. The wire format is specified in [signaling-protocol.md](signaling-protocol.md); failure handling and resource release are in [lifecycle.md](lifecycle.md).

## Components

```mermaid
flowchart TB
  subgraph RN["React Native (TypeScript, JS thread)"]
    Screens["Screens and navigation<br/>routeFor(phase, mode)"]
    Store["callStore (zustand)<br/>mirror of the native snapshot"]
    Wrapper["core/native.ts<br/>typed module wrapper"]
    Perm["permissions gate"]
    Screens --> Store
    Screens --> Perm
    Store --> Wrapper
  end

  subgraph Surface["New Architecture surface"]
    TM["TurboModule CoveCall<br/>methods and events"]
    FV["Fabric view CoveVideoView"]
  end

  subgraph Native["Native Android (Kotlin)"]
    Engine["CoveCallEngine<br/>wiring, one Cove-call thread"]
    Ctl["CallController<br/>state machine, protocol, reconnection"]
    Sig["SignalingTransport<br/>TCP, line-delimited JSON"]
    Nsd["NsdController<br/>advertise and browse"]
    Net["NetworkMonitor"]
    Media["WebRtcMediaEngine<br/>Cove-media thread"]
    Audio["CallAudioController<br/>focus, mode, routes, devices"]
    Svc["CallForegroundService<br/>session: connectedDevice,<br/>camera and microphone in calls"]
    Ringer["CallRinger<br/>ringtone, vibration, ringback"]
    Bridge["CallActivityBridge<br/>window flags, picture-in-picture"]
    Notif["IncomingCallNotifier<br/>CallStyle, full-screen intent"]
    Actions["CallActionReceiver<br/>notification and PiP actions"]
    Act["MainActivity"]
    Sinks["VideoSinkRegistry"]
    Engine --> Ctl
    Ctl -->|"SignalingPort"| Sig
    Ctl -->|"DiscoveryPort"| Nsd
    Ctl -->|"MediaEngine"| Media
    Ctl -->|"DeviceServices"| Audio
    Ctl -->|"DeviceServices"| Svc
    Ctl -->|"Ringer"| Ringer
    Ctl -->|"CallUi"| Bridge
    Ctl -->|"CallUi"| Notif
    Bridge --> Act
    Act -->|"Accept, PiP changes"| Ctl
    Actions -->|"Decline, End, Stop, Leave, mute"| Ctl
    Net -->|"network changes"| Ctl
    Media --> Sinks
  end

  Wrapper -->|"Promise calls"| TM
  TM -->|"onStateChanged, onNotice, onHostFound, onHostLost"| Wrapper
  TM --> Engine
  FV -->|"binds renderer to the current track"| Sinks
  Screens --> FV
  Sig <-->|"TCP, port 47800 by default"| Peer["Other phone"]
  Nsd <-.->|"mDNS _cove._tcp"| Peer
  Media <-->|"SRTP over UDP, host candidates"| Peer
```

The controller depends on small interfaces only (`SignalingPort`, `DiscoveryPort`, `MediaEngine`, `DeviceServices`, `Ringer`, `CallUi`, plus `CallScheduler` and `CallOutput`; all in `call/CallPorts.kt`). `CoveCallEngine` (`call/platform/`) implements them on top of Android and libwebrtc. That is what lets `CallControllerTest` run the real state machine on the JVM with fakes and a virtual clock, `CallEffectsTest` check every side effect against every way a ring or a call can end, and `LoopbackCallTest` run two controllers against each other over real sockets.

**Side effects are derived from state.** After every event the controller publishes, and `syncEffects()` compares what each effect should be with what it last asked for: the ringer (incoming ringtone on the host, ringback on the caller), the audio route (`AudioRoutes.effective` over the present devices and the user's choice), the `WindowPolicy` (keep-screen-on, show-when-locked, turn-screen-on, picture-in-picture armed, mute state for the PiP action), the incoming-call notification (host ringing while the app is not in front), and the session service (`ServiceSpec`: text, camera and microphone types, notification action). A port is called only when its wanted state changes. No code path has to remember to stop the ringtone or remove the notification: an ended ring has no ringer and no notification, whichever way it ended (`CallEffectsTest` runs ten endings: accept, reject, cancel, timeout, socket drop, network loss, stop hosting, leave, shutdown, media failure).

**Activity-bound features.** `MainActivity` is created and destroyed by Android independently of the engine, so `CallActivityBridge` (a process-wide object, main thread) keeps the latest `WindowPolicy` and applies it to whichever activity exists, now or when it is created. It also turns the notification's Accept (`ACTION_ANSWER`) into `answerFromNotification()` after `onResume`, when the app counts as in front, and reports picture-in-picture changes. `MainActivity` keeps React Native resumed while in picture-in-picture, because React Native pauses Fabric mounting when the activity pauses and the small window would otherwise freeze.

**Data flow.** JS calls a method; the module posts it to the controller's thread and settles the Promise from there. Every change of state results in one complete `CallSnapshot` pushed through `onStateChanged` (only when it differs from the last one published, and once more on every return to the foreground as a defensive re-sync), so the UI is idempotent and has no event-ordering problems. One-shot facts (a call was rejected, the peer left, audio was interrupted) go through `onNotice`. The store (`src/core/callStore.ts`) keeps only what native does not know: which flow the user chose on Home before a session exists, the list of discovered hosts, the last notice and the summary of the last call. Once a session exists, the flow follows the snapshot's `role`, so the UI cannot disagree with native about it: a session the store did not start itself (the debug receiver) or a first `getState()` that loses the race with the first event used to leave the flow unset, and the navigator then showed Home even during a call. `src/navigation/routes.ts` is the single place where phase and mode decide which screen is shown.

**Video.** JS never receives a stream id. `CoveVideoView` wraps a `SurfaceViewRenderer`; it registers with `VideoSinkRegistry`, which attaches it to the current local or remote track and re-attaches when the track changes (camera switch, reconnect, new call). The media thread always detaches a track from the registry before disposing it.

## Threading model

```mermaid
flowchart LR
  subgraph JS["JS thread (Hermes)"]
    JSAPI["store and TurboModule calls"]
  end
  subgraph Main["Main thread"]
    UI["Fabric views, CoveVideoView,<br/>lifecycle callbacks, CallActivityBridge,<br/>service and notification actions"]
  end
  subgraph Call["Cove-call (ControlLoop, single thread)"]
    CC["CallController, timers,<br/>NsdController, NetworkMonitor state,<br/>service and audio adapters"]
  end
  subgraph MediaT["Cove-media (ControlLoop)"]
    ME["WebRtcMediaEngine session,<br/>peer connection, camera"]
  end
  subgraph RingT["Cove-ringer (HandlerThread)"]
    RG["CallRinger: ringtone, vibration,<br/>ringback AudioTrack"]
  end
  subgraph IO["Socket threads"]
    Acc["Cove-accept"]
    Pool["Cove-io pool<br/>connects, busy replies"]
    RW["Cove-reader-N and Cove-writer-N<br/>per connection"]
  end
  subgraph Lib["libwebrtc and system threads"]
    W["WebRTC signaling, worker and network threads,<br/>Cove-camera, audio device threads"]
    S["NsdManager, ConnectivityManager,<br/>AudioManager callbacks"]
  end

  JSAPI -->|"post"| CC
  CC -->|"emit events"| JSAPI
  UI -->|"onHostResume, onHostPause"| CC
  CC -->|"post commands"| ME
  CC -->|"start, stop"| RG
  CC -->|"window policy, PiP"| UI
  ME -->|"deliver results"| CC
  RW -->|"post events"| CC
  CC -->|"send, close"| RW
  Acc --> RW
  Pool --> CC
  W -->|"hop to Cove-media or Cove-call"| ME
  S -->|"re-posted"| CC
```

The rule is that **all call state is confined to one thread**, `Cove-call`, a single-threaded `ScheduledThreadPoolExecutor` (`localpeer/ControlLoop.kt`). Module calls, socket events, connect results, NSD callbacks, network and audio-focus callbacks, service answers, media events and timers are all posted to it, so `CallController` has no locks and never runs re-entrantly. Where something returns later (a connect result, an SDP callback, a timer) the continuation re-checks that it is still current before acting: a captured `Call` or `Reconnect` object that is no longer the current one, a signaling connection id that is not `connectionId`, a changed `hostEpoch`, or a call id that is not the current call's. Stale continuations do nothing.

- `Cove-media` owns every libwebrtc object of the current call, so creating and disposing peer connections and capturers never runs on the main thread or blocks the controller (`stopCapture` waits for the camera to close). libwebrtc's own threads hop to `Cove-media` or `Cove-call` before touching state.
- Socket threads do the blocking I/O only. A connection emits `connected`, `message` and `disconnected` in order under one shared lock, and `disconnected` is emitted at most once. The writer thread serialises everything written to a socket, including the heartbeat, so a slow peer never blocks the controller.
- The few real locks: `SignalingTransport` (peer slot), `CallAudioController` (its callbacks hop threads before taking it), and `VideoSinkRegistry` (main thread registers views, media thread sets tracks).
- `Cove-ringer` owns the ringtone, the vibration and the ringback `AudioTrack`, so opening the ringtone never blocks the controller and start/stop keep their order.
- The main thread owns everything bound to the activity: `CallActivityBridge` keeps the controller's `WindowPolicy` (posted to it) and reports picture-in-picture changes and the notification's Accept back to `Cove-call`. `CallActionReceiver` runs on the main thread too and forwards the notification and picture-in-picture actions to `Cove-call`. `IncomingCallNotifier` posts and removes its notification directly from `Cove-call`.
- Events are emitted to JS from `Cove-call`; the module drops them once `invalidate()` has set its flag.

## Call state machine

Phases come from `src/specs/NativeCoveCall.ts` (`CallSnapshot.phase`). Both roles share the machine; host-only and client-only transitions are marked.

```mermaid
stateDiagram-v2
  [*] --> idle
  idle --> hosting : host starts server
  idle --> connecting : client connectToHost
  connecting --> joined : joined received
  connecting --> idle : join failed or cancelled
  hosting --> joined : client joined
  hosting --> idle : stopLocalServer
  joined --> hosting : host, client left or window expired
  joined --> idle : client leaves, stopLocalServer, or host closed the room
  joined --> outgoing : client startVideoCall
  joined --> incoming : host receives call-request
  outgoing --> negotiating : call-accept
  outgoing --> joined : rejected, cancelled or unanswered 45 s
  incoming --> negotiating : host acceptCall
  incoming --> joined : rejected, cancelled or unanswered 45 s
  negotiating --> inCall : ICE connected
  negotiating --> joined : call ended
  inCall --> joined : call ended by either side
  joined --> reconnecting : socket or network lost
  outgoing --> reconnecting : socket or network lost
  incoming --> reconnecting : socket or network lost
  negotiating --> reconnecting : ICE failed, socket or network lost
  inCall --> reconnecting : ICE failed or disconnected 4 s, socket or network lost
  reconnecting --> inCall : restored with a call
  reconnecting --> joined : restored without a call, or call media not restored in 30 s
  reconnecting --> hosting : host, 30 s window expired
  reconnecting --> idle : client, 30 s window expired or room gone
```

Notes on the diagram:

- `outgoing` and `incoming` that are interrupted by a drop do not survive it: the client ends the call with `call-failed`, the host drops the ring silently, and the machine continues in `reconnecting` without a call. Only an accepted call (`negotiating`, `inCall`) is resumed.
- `reconnecting` means the room link, and the call if `callActive`, dropped unexpectedly. The window is 30 s, shared by socket and ICE recovery.
- A call "exists" from the moment the client sends `call-request` (client) or the host accepts (host) until it ends. Ending it releases camera, microphone, audio mode and focus and the peer connection, drops the camera and microphone types of the session service, clears keep-screen-on and picture-in-picture, and returns both sides to `joined`. Only leave, stop server, shutdown, or an expired window end the room.
- `callActive` is true for `negotiating`, `inCall` and `reconnecting` when an accepted call was up.
- A client that leaves, or whose host stops hosting, goes to `idle`. A host whose client left goes back to `hosting`; a host that stops its server goes to `idle`.

## Sequence diagrams

### Discovery and join

```mermaid
sequenceDiagram
  participant HUI as Host UI
  participant H as Host native
  participant C as Client native
  participant CUI as Client UI
  HUI->>H: startLocalServer(name)
  H->>H: bind TCP 47800 (or any free port), generate room ID
  H->>H: NSD register _cove._tcp, TXT room and v
  H-->>HUI: ServerInfo, phase hosting
  CUI->>C: startDiscovery()
  C->>C: NSD browse, resolve IPv4 and TXT
  C-->>CUI: onHostFound(name, address, port, roomId)
  CUI->>C: connectToHost(ip, port, roomId, name)
  C->>H: TCP connect
  C->>H: join (v, roomId, name, sessionId, resume false)
  H->>H: check version, room ID, free slot
  H->>C: joined (name, roomId, callActive false)
  H-->>HUI: phase joined, notice peer-joined
  C-->>CUI: promise resolves, phase joined
```

With manual entry the NSD steps are skipped: the user types address, port and room ID and the flow continues at `connectToHost`. A wrong room ID gets `join-rejected` with reason `room` (`E_ROOM`), a second device gets `busy` (`E_BUSY`).

### Call accepted

```mermaid
sequenceDiagram
  participant CUI as Client UI
  participant C as Client native
  participant H as Host native
  participant HUI as Host UI
  CUI->>C: startVideoCall()
  C->>C: audio mode and focus, camera and mic, service camera and microphone types, ringback
  C->>H: call-request
  C->>H: media
  H-->>HUI: phase incoming
  H->>H: ringtone and vibration, call notification if not in front
  HUI->>H: acceptCall()
  H->>H: stop ringing, audio mode and focus, camera and mic, service camera and microphone types
  H->>C: call-accept
  H->>C: media
  H->>H: open peer connection, create offer
  H->>C: offer (sdp, restart false)
  C->>C: open peer connection, apply offer, create answer
  C->>H: answer (sdp)
  H->>C: ice (host candidates)
  C->>H: ice (host candidates)
  Note over H,C: ICE connects directly, SRTP media flows, both phase inCall
  CUI->>C: endCall()
  C->>H: call-end
  Note over H,C: both release camera, audio and service and return to joined
```

Candidates produced while an SDP is being created are held until that SDP has been sent, and candidates that arrive before their description is applied are queued (`CallController.kt`: `holdLocalCandidates`, `pendingRemoteCandidates`).

### Call rejected

```mermaid
sequenceDiagram
  participant C as Client native
  participant H as Host native
  participant HUI as Host UI
  C->>H: call-request
  H-->>HUI: phase incoming
  HUI->>H: rejectCall()
  H->>C: call-reject
  Note over C: call resources released, notice call-rejected
  Note over C,H: both phase joined, the room stays connected
```

Cancel (`call-cancel` from the client before an answer) and the 45 s unanswered timeout end the same way, with notices `call-cancelled` and `call-unanswered`.

### Reconnection with ICE restart

```mermaid
sequenceDiagram
  participant C as Client native
  participant H as Host native
  Note over C,H: call in progress, signaling socket and media up
  Note over C,H: connection lost, no bytes for 6 s or network lost
  C->>C: phase reconnecting, start 30 s window, start NSD browsing
  H->>H: phase reconnecting, start 30 s window, reserve the client slot
  loop backoff 0.5, 1, 2, 4 s
    C->>C: pick target, rediscovered address or last known
    C->>H: TCP connect
  end
  C->>H: join (same sessionId, resume true)
  H->>C: joined (callActive true)
  H->>C: media
  H->>C: offer (sdp, restart true)
  C->>H: answer (sdp)
  Note over C,H: ICE restart on the same peer connection, new candidates exchanged
  Note over C,H: ICE connected again, phase inCall, notice reconnected
```

If only ICE failed while the socket stays up, no redial is needed: the client sends `restart-request` (or the host sends the restart offer itself) and the flow continues at the offer. A 6 s tick repeats the client's `restart-request`, and the host re-offers only when no offer is outstanding, until the window expires. If the window expires, the client returns to `idle` and the host to `hosting`, both with a `connection-lost` notice (or, when only the media could not be restored, `call-failed` and both stay `joined`). See [lifecycle.md](lifecycle.md#reconnection).

## Architectural decisions and alternatives

### The call lives in Kotlin, not in JS

The assignment makes native Kotlin integration mandatory and asks for native camera, audio and WebRTC. Beyond that requirement there are engineering reasons. A call is a long-lived, concurrent system of sockets, timers, system callbacks and native resources; it has to outlive screens and JS reloads, keep running when the app is in the background, and be torn down deterministically. In JS, a state machine fed by native events would run on a thread that is not the one producing the events, and any bridge hop adds reordering and latency exactly where ordering matters (SDP before candidates, `joined` before `call-request`). Keeping the machine in one confined Kotlin thread avoids locks and makes it testable on the JVM without an emulator or a JS runtime (101 tests, including two controllers talking over real sockets).

*Alternative:* a JS-side WebRTC wrapper library with signaling and the call state machine in JS. It would shorten the code, but it moves the controller and its timers into JS, ties teardown to the JS runtime being alive, and does not satisfy the assignment's requirement for a native Kotlin implementation exposed through native methods and events. The cost of the chosen design is more native code and no iOS path.

### TurboModule and a Fabric component, not legacy bridge modules

The project is on the New Architecture, so the API is a codegen-typed TurboModule (`src/specs/NativeCoveCall.ts`) and the video surface is a Fabric component (`src/specs/CoveVideoViewNativeComponent.ts`). The typed spec is the contract between the two halves: codegen generates the Kotlin abstract class the module extends (`NativeCoveCallSpec`), so a method or event that drifts between JS and Kotlin fails at build time. Events are typed `EventEmitter`s rather than string-named `DeviceEventEmitter` events. The legacy `NativeModules`/`RCTEventEmitter`/`ViewManager`-with-`UIManager` route is on its way out and would add the interop layer for no benefit. Props of the video view are typed and the view is created and dropped by Fabric, which `CoveVideoView` handles explicitly (release on detach, re-init on re-attach).

*Alternative:* legacy bridge module and `requireNativeComponent`. Rejected because it needs the interop layer on the New Architecture and loses build-time type checking of the contract.

### Raw TCP with line-delimited JSON, not WebSocket

The assignment allows "TCP / WebSocket". TCP was chosen because the host must run the server inside the app. Android has no WebSocket server in the platform; that would mean adding a third-party server library plus the HTTP upgrade handshake, framing, masking and ping/pong, to carry about fifteen small messages between two peers. A `ServerSocket` and one JSON object per line is a few hundred lines that can be unit-tested on the JVM with no Android dependency (`SignalingTransport` uses plain `java.net`), and the framing is trivial to specify and to bound (1 MiB line limit). The application-level heartbeat (a `#` line every 2 s, 6 s timeout) gives deterministic dead-peer detection that does not depend on TCP keepalive settings, which are measured in minutes.

*Trade-off:* no browser or off-the-shelf tooling can speak to it, and there is no transport-level encryption or authentication (see below). Neither matters for a two-phone LAN demonstration, but both would for anything else.

### NSD plus manual IP entry

Android NSD (`_cove._tcp`) gives zero-configuration discovery and carries the room ID and protocol version in the TXT record, so the client lists hosts by name and can show the room without typing it. It is not reliable everywhere: some routers and guest networks drop multicast, Wi-Fi power-save filters it, and OEM stacks differ. So the host always displays its address, port and room ID and the client has a manual entry sheet; both paths end in the same `connectToHost`. The host and the browser take a multicast lock while advertising and browsing. NSD registration failure does not fail hosting: the server still runs, an `error` notice explains that discovery is unavailable, and manual entry works. During a reconnect the client browses again, since the host's address may have changed.

*Alternatives:* a custom UDP broadcast/multicast beacon (more code, same multicast dependence), or manual entry only (poor UX). NSD is the technology the assignment names.

### Host-only offers: no glare

The host always creates the offer, for the first negotiation and for every ICE restart. The client only answers. Two peers that can both offer need glare resolution (rollback, politeness rules); with a fixed caller/callee asymmetry already imposed by the product (the client calls, the host answers), the simpler rule removes the problem. The cost is one extra message in one case: when only the client's ICE failed it cannot start the restart itself and sends `restart-request`, and the host replies with the restart offer.

### No STUN/TURN: what that implies

The assignment says no STUN or TURN server may be required and asks to explain connectivity limits. The peer connection is created with an empty ICE server list, so only **host candidates** are gathered (the devices' own LAN addresses). Consequences:

- **Same subnet (same L2 segment or routed LAN with no NAT) only.** Two phones behind different NATs, on different networks or across the internet cannot connect; there is no server-reflexive or relayed candidate to try.
- **Client isolation.** Many routers, public Wi-Fi and most "guest" networks block traffic between wireless clients. Signaling TCP and ICE UDP then fail even though both phones are "on the same Wi-Fi".
- **VPNs.** An active VPN that captures local traffic can break LAN reachability. `NetworkMonitor` ignores VPN networks when reading current networks, and candidates from cellular interfaces are skipped (`candidateNetworkPolicy = LOW_COST`), but a full-tunnel VPN is outside what the app handles.
- **IPv4 only** for discovery, the address shown on the host screen, and manual entry (`NsdController.ipv4Of`, `NetworkMonitor`, `validation.ts`). ICE itself would gather IPv6 candidates if the interfaces had them; that path was not exercised.
- **UDP only for media.** TCP ICE candidates are disabled (`tcpCandidatePolicy = DISABLED`), so a firewall that blocks UDP between the phones breaks media while signaling still works.
- **A network change** (Wi-Fi switch, hotspot toggle) changes the local address. The reconnection logic is designed for this (rediscovery, redial, ICE restart), but only a heartbeat-timeout reconnect has been run, on emulators. Moving to a network that cannot reach the peer ends the call when the 30 s window expires.
- **Hotspot.** The server socket binds the wildcard address, so it serves a hotspot interface too, and `NetworkMonitor` has a best-effort fallback to detect the hotspot address by interface name. Not verified on a device.

On a plain home network none of this matters, which is what the assignment targets.

### One client per host

The host has a single slot. A second device receives `{"t":"busy"}` at the transport level (or `join-rejected` reason `busy` while the slot is reserved for a dropped client). This keeps the model a two-party call, so the controller, media engine and UI each deal with exactly one peer connection. The slot is held for the client's `sessionId` during its reconnect window, so a third device cannot steal it, while a new connection from the same address as the current client replaces the old socket (the client reconnecting before the host's 6 s timeout noticed the old one died). Multi-party would need a different media topology (mesh or SFU) and is out of scope.

### One session service with changing types, no Telecom integration

A host waits in the background for a call, so something has to keep its process, server socket and NSD advertisement alive between calls; a joined client has to keep its connection. The session service does that for the whole session with the `connectedDevice` type (the app keeps a connection to another device), and adds `camera|microphone` only while a call captures, because those types must match what is in use and can only be added while the app is in front. One service whose types change (`startForeground` again on the running service) keeps one notification for the whole session, with the text and action of the current phase, instead of two services and two notifications.

*Alternatives:* `dataSync` has a daily time limit on Android 15+; `specialUse` is a catch-all that needs a written justification at Play review; `phoneCall` requires the app to be a self-managed `ConnectionService`. That Telecom integration would also bring the system's incoming-call UI, car and Bluetooth call buttons, and audio routing through `CallEndpoint`, but it is a second state machine to keep in step with the controller, and the call-style notification, full-screen intent and `AudioManager` routing used here cover what a two-phone LAN call needs. It is the natural next step for a production calling app.

### The libwebrtc artifact: `org.jitsi:webrtc`

The project depends on `org.jitsi:webrtc:155.0.1` (libwebrtc M155) and uses the `org.webrtc` Java API directly from Kotlin (`PeerConnectionFactory`, `Camera2Enumerator`, `JavaAudioDeviceModule`, `SurfaceViewRenderer`). The reason recorded next to the dependency in `android/app/build.gradle` is 16 KB page-size support: the 64-bit native libraries of this build have 16 KB-aligned LOAD segments, which devices with 16 KB pages (required for target SDK 37) need. The app was run on an API 37 emulator with 16 KB pages. The 32-bit ABIs (armeabi-v7a, x86) are in the universal APK, but the 16 KB requirement concerns 64-bit devices. The version is pinned exactly, so upgrading libwebrtc is a deliberate step.

## Connectivity limitations

The limitations are those described under *No STUN/TURN* above (same subnet, client isolation, VPNs, no NAT traversal, IPv4 only, UDP only for media) plus *One client per host*. They follow from the assignment's local-network scope. The remaining unresolved issues are listed in the [README](../README.md#known-limitations-and-unresolved-issues).

## Security notes

Signaling is plain TCP with no authentication or encryption; the 6-character room ID is the only check, compared case-insensitively. WebRTC media is encrypted by DTLS-SRTP, but the DTLS fingerprints travel in the SDP over that unauthenticated channel. That is acceptable for a trusted-LAN demo and is listed as a limitation rather than solved.
