# Cove

Cove is an Android-only React Native app (0.89.1, TypeScript, New Architecture) for direct video calls between two phones on the same Wi-Fi network or hotspot. One phone hosts a room, the other discovers it (or types its address) and calls. There is no cloud backend, no Firebase or Supabase, no external signaling server and no STUN/TURN server: signaling runs over a TCP socket between the two phones and the media goes peer-to-peer over WebRTC with host ICE candidates.

The whole call is implemented natively in Kotlin: signaling server and client, NSD discovery, the call state machine, the WebRTC peer connection, camera, audio routing and focus, ringing, reconnection, the session foreground service with its notifications, picture-in-picture and the window flags for the lock screen. React Native renders the UI and mirrors the state that native pushes to it. JS never touches a socket, a camera or a peer connection.

| Document | Content |
|---|---|
| [docs/architecture.md](docs/architecture.md) | Component and threading diagrams, call state machine, sequence diagrams, architectural decisions and alternatives, connectivity limitations |
| [docs/signaling-protocol.md](docs/signaling-protocol.md) | Wire protocol v2: transport, discovery, messages, flows |
| [docs/lifecycle.md](docs/lifecycle.md) | Connection handling and lifecycle management: failures, reconnection, background, permissions, audio interruptions, resource release |

## Status

- **Automated checks (all passing):** 101 Kotlin JVM unit tests (call controller with fakes, the derived side effects of the controller (ringing, session service, incoming-call notification, window policy, picture-in-picture, audio routes), protocol, a loopback two-controller call over real sockets, signaling transport, line reader); 66 Jest tests (store, native wrapper, routing, screen render smoke tests); `tsc` and ESLint clean; debug build and Android lint (0 errors).
- **Run on two Android emulators** (API 35, and API 37 with 16 KB pages) on a shared virtual Wi-Fi: hosting, NSD discovery with room ID, manual address entry, join, ring, accept, two-way video with direct host ICE candidates, camera toggle really stopping capture, end call returning both devices to the room, resource release after a call (no camera client, the session service back to `connectedDevice` only, audio mode normal), a real reconnect after a 6 s heartbeat timeout with ICE restart, reconnect-window expiry at 30 s, the call continuing in the background under the foreground service, and an audio interruption simulated through a debug hook. The additional native features (see [Additional native features](#additional-native-features)) were run on the same emulators: keep-screen-on, ringing in each ringer mode (checked through `dumpsys`, not by ear), the session service and its notification actions, the incoming-call notification with Decline and Accept (app in the background, activity destroyed, device locked), picture-in-picture with its actions, swipe-away, and the audio route API with the one output (the loudspeaker) that both emulator images report.
- **Minified release APK run on the same two emulators** (the arm64-v8a APK, launched without Metro): host, NSD discovery, join, ring, accept, two-way video, mute, camera toggle, camera switch, picture-in-picture and back, end call, leave, and the incoming-call notification with Accept while the host app was in the background. No `ClassNotFoundException`, `NoSuchMethodError`, `UnsatisfiedLinkError` or `JNI DETECTED ERROR` in logcat.
- **Not yet verified on two physical phones.** The assignment requires the section 8 scenarios to be demonstrated on physical devices. That test and the screen recording are pending. Everything above is unverified on real hardware, in particular: real audio quality and echo, the ringtone, ringback and vibration as heard and felt, earpiece/speaker routing, Bluetooth and wired headsets, an interruption by a real phone call, permission deny-then-grant on a device, the local-network permission denial path, Wi-Fi hotspot mode, and OEM background restrictions.

> **Pending deliverables (placeholders, to be filled before submission)**
>
> - Screen recording of a two-device call: `TODO: add link`
> - Test APK: build with `./gradlew assembleRelease` in `android/`; for phones use `android/app/build/outputs/apk/release/app-arm64-v8a-release.apk` (30 MB), for x86_64 emulators `app-universal-release.apk` (signed with the debug keystore, for testing only). Download: [Cove v1.0.0 release](https://github.com/mohdzeeshan/cove-p2p-video-call/releases/tag/v1.0.0).

## Requirements coverage

Verification column: **U** = covered by automated tests (JVM or Jest); **E** = run on the two emulators described under Status; **-** = no recorded verification. **No row has been verified on physical phones yet**, so that is not repeated per row. "Not verified" means implemented but not exercised by a recorded test or run.

### Module 1: Host and Client connection

| # | Requirement | Implementation | Verified |
|---|---|---|---|
| 1 | Host and Client modes | `src/screens/HomeScreen.tsx` (mode choice), `src/core/callStore.ts`; role in `android/app/src/main/java/com/localcall/call/CallController.kt` | U, E |
| 2 | Host starts and stops a local server | `startLocalServer` / `stopLocalServer`: `CallController.kt`, `localpeer/SignalingTransport.kt` (`ServerSocket`, preferred port 47800) | Start: U, E. Stop: U |
| 3 | Unique room ID | `RoomIds` in `call/Protocol.kt`: 6 characters from an alphabet without lookalikes, random per hosting session; not coordinated across devices | U, E |
| 4 | Client discovers the host or enters its IP | NSD `_cove._tcp` in `localpeer/NsdController.kt`; `src/screens/DiscoveryScreen.tsx`, `src/components/ManualConnectSheet.tsx` (IPv4, port, room ID) | U, E |
| 5 | Establish a local connection | `SignalingTransport.kt`, `SignalingConnection.kt`, join handshake in `CallController.kt` | U (including `LoopbackCallTest`, real sockets), E |
| 6 | Display connection status | `phase` and `networkAvailable` in the snapshot; `HostLobbyScreen`, `DiscoveryScreen`, `RoomScreen`, `CallScreen` banners | U (screen render smoke tests only) |
| 7 | Handle connection failures | Error codes `E_CONNECT`, `E_ROOM`, `E_BUSY`, `E_VERSION`, `E_PERMISSION`, 5 s connect and 8 s join timeouts (`CallPorts.kt`, `SignalingTransport.kt`); mapped to messages in `callStore.ts` | U |
| 8 | Handle unexpected disconnections | Heartbeat (`SignalingConnection.kt`), ICE states and network callback (`CallController.kt`, `NetworkMonitor.kt`) | U, E (heartbeat timeout) |
| 9 | Reconnection | 30 s window, backoff, NSD rediscovery, ICE restart: `CallController.kt` (`enterReconnecting`, `tick`, `maybeRestored`) | U, E (reconnect after heartbeat timeout; window expiry) |

### Module 2: Video calling

| # | Requirement | Implementation | Verified |
|---|---|---|---|
| 1 | Initiate a call from Client to Host | `startVideoCall`: `RoomScreen.tsx`, `CallController.kt` (`call-request`) | U, E |
| 2 | Incoming call screen on Host | `src/screens/IncomingScreen.tsx`; in the background a call-style notification (`call/platform/IncomingCallNotifier.kt`) | U (render smoke; notification state in `CallEffectsTest`), E (ring, notification) |
| 3 | Accept and reject | `acceptCall` / `rejectCall`: `IncomingScreen.tsx`, `CallController.kt`; Accept and Decline in the notification | Accept: U, E (in the app and from the notification). Reject: U, E (Decline from the notification) |
| 4 | Two-way video | `call/webrtc/WebRtcMediaEngine.kt` (Unified Plan, Camera2 capturer, 640x480 at 24 fps) | E |
| 5 | Two-way audio | Same engine (audio track, `JavaAudioDeviceModule` in `WebRtcRuntime.kt`), `localpeer/CallAudioController.kt` | Not verified (audio flow is not part of the recorded runs) |
| 6 | Local and remote previews | Fabric view `CoveVideoView` (`call/view/`), `src/components/VideoView.tsx`, `src/screens/CallScreen.tsx` | E |
| 7 | Enable/disable camera | `toggleCamera` stops and restarts the capturer, not only the track (`WebRtcMediaEngine.setCameraEnabled`) | U, E |
| 8 | Switch front/rear camera | `switchCamera` (`WebRtcMediaEngine.switchCamera`, `ControlBar.tsx`) | Not verified |
| 9 | Mute/unmute microphone | `toggleMicrophone` | U |
| 10 | End the call | `endCall`; either side, both return to the room | U (both directions), E |

### Module 3: Native Android integration

| # | Requirement | Implementation | Verified |
|---|---|---|---|
| 1 | Camera, audio, video in native Android | Kotlin + libwebrtc `org.jitsi:webrtc`: Camera2 capturer, WebRTC audio device module, `AudioManager` focus/mode/routing | E (video, camera); audio see Module 2 |
| 2 | Native methods exposed to RN | TurboModule `CoveCall`: `src/specs/NativeCoveCall.ts`, `call/CoveCallModule.kt`. The assignment's examples are all present; `connectToHost(ip, port, roomId, displayName)` and `startLocalServer(displayName)` take extra arguments | U (wrapper and store tests with a mocked module), E |
| 3 | Native events to RN | `onStateChanged` (full snapshot), `onNotice`, `onHostFound`, `onHostLost` | U, E |
| 4 | Native UI component | Fabric view `CoveVideoView`: `src/specs/CoveVideoViewNativeComponent.ts`, `call/view/CoveVideoView.kt` | E |

### Module 4: Connection and lifecycle management

Details in [docs/lifecycle.md](docs/lifecycle.md).

| # | Requirement | Implementation | Verified |
|---|---|---|---|
| 1 | Network disconnection during calls | Heartbeat, ICE `failed` / `disconnected` > 4 s, `NetworkMonitor.kt` | U (including network loss through a fake monitor), E (heartbeat timeout) |
| 2 | Call termination from either device | `call-end`, `leave`, `call-cancel` handling in `CallController.kt` | U (both directions), E (end call) |
| 3 | Background / foreground | Session service `CallForegroundService` (`connectedDevice` for the whole session, plus camera and microphone during a call), `CoveCallModule` lifecycle callbacks, camera recovery on resume, picture-in-picture | U, E (call continues in the background and in picture-in-picture; a backgrounded host rings and is answered from the notification) |
| 4 | Permission denial | JS gate `src/permissions/`, native re-check (`E_PERMISSION`), Settings deep link, silent re-check on return | U (controller refuses; JS error mapping). Deny-then-grant on a device: not verified |
| 5 | Audio interruptions | Audio focus handling in `CallAudioController.kt` and `CallController.kt` | U, E (simulated through a debug hook) |
| 6 | Release camera, audio, WebRTC | `releaseCall`, `WebRtcMediaEngine.dispose`, `CallAudioController.disable`; the session service drops its camera and microphone types after a call and stops with the session | U, E |
| 7 | No duplicate listeners or leaks | Single-threaded controller with epoch/id guards, idempotent teardown, `invalidate()`; JS subscribes once and detaches on reload | U (store subscribes once, detach removes subscriptions; shutdown releases everything). No leak profiling was done |

### Additional native features

Beyond the assignment's modules. The controller derives every one of these effects from its state (`CallController.syncEffects`) and calls a port only when the wanted state changes, so each is covered by JVM tests in `CallEffectsTest`; the Android adapters were run on the emulators. Details in [docs/lifecycle.md](docs/lifecycle.md#background-and-foreground) and [docs/architecture.md](docs/architecture.md#components).

| Feature | Implementation | Verified |
|---|---|---|
| Keep-awake and lock screen | `WindowPolicy` from the controller, applied by `call/platform/CallActivityBridge.kt`: `FLAG_KEEP_SCREEN_ON` and show-when-locked while a call rings or exists, turn-screen-on for an incoming ring | U, E (screen held during the ring and the call and released after it; an incoming ring woke the screen and showed over a PIN lock screen) |
| Ringing | `Ringer` port, `localpeer/CallRinger.kt`: host plays the default ringtone and vibrates as the ringer mode allows; the caller hears a ringback tone in the call audio path; both stop on every end of the ring | U, E (player and vibrator state checked with `dumpsys` in normal, vibrate and silent mode; the communication audio mode held through a 16 s outgoing ring). Not listened to |
| Session foreground service | `localpeer/CallForegroundService.kt`, `CallServiceController.kt`: runs for the whole session (hosting, joined, ringing, calls, reconnecting) with type `connectedDevice`, plus `camera\|microphone` only during a call; notification text per phase with Stop, Leave or End call (`call/platform/CallActionReceiver.kt`) | U, E (types and texts per phase; Stop, Leave and End call from the notification, the peer receiving `leave` or `call-end`) |
| Incoming-call notification | `call/platform/IncomingCallNotifier.kt`: `CallStyle.forIncomingCall` on a high-importance channel when the app is not in front, full-screen intent where permitted, Decline and Accept; removed on every end of the ring | U, E (app in the background, activity destroyed, device locked with and without a PIN, full-screen intent denied; Accept and Decline from the notification; tapping the body) |
| Swipe-away | `CallForegroundService.onTaskRemoved` ends the session natively and stops the service | E (host in a call on API 35: the peer received `call-end` and `leave`; joined client on API 37: the host received `leave`). No JVM test of the service itself |
| Picture-in-picture | `CallActivityBridge.kt`, `MainActivity.kt`: auto-enter on API 31+, `onUserLeaveHint` on API 26 to 30, `enterPictureInPicture()`; aspect ratio of the remote video, source rect hint, mute/unmute and end-call actions; `pictureInPicture` in the snapshot; armed only during negotiating, in call and a call reconnect | U, E (auto-enter on Home on both emulators, explicit enter, mute and end actions, expand, dismissing keeps the call). The API 26 to 30 path: not verified |
| Audio route picker | `call/AudioRoutes.kt` (rules), `localpeer/CallAudioController.kt` (devices): `availableAudioRoutes`, `audioRoute`, `setAudioRoute`; default bluetooth > wired > speaker; follows devices being connected and removed; `setSpeakerOn` is a route choice | U, E (only the loudspeaker exists on both emulator images: `speaker` resolves, `earpiece` and `bluetooth` are rejected with `E_STATE`). Earpiece, wired and Bluetooth routing: not verified |

### Section 8 test scenarios

All 14 scenarios are **pending on two physical devices**. The column shows what exists today.

| Scenario | Today |
|---|---|
| Host starts the local server | U, E |
| Client discovers and connects to Host | U, E (NSD and manual entry) |
| Client initiates a video call | U, E |
| Host accepts and rejects incoming calls | Accept: U, E. Reject: U, E (Decline from the notification) |
| Both devices receive live video and audio | Video: E. Audio: not verified |
| Camera switching works | Not verified |
| Microphone mute/unmute works | U |
| Camera enable/disable works | U, E |
| Either device can terminate the call | U both directions; E for ending a call |
| Network disconnects during a call | U; E for a heartbeat timeout |
| Network reconnects | U; E for the reconnect with ICE restart |
| App moves to background and foreground | U; E for the call surviving in the background and in picture-in-picture |
| Permissions are denied and granted again | U (partial); not verified on a device |
| Resources are released after ending the call | U, E |

## Prerequisites

- Node.js 24 (the project was built with Node 24; `package.json` requires `>= 22.11.0`) and npm.
- JDK 17.
- Android SDK with platform 37 (`compileSdk` and `targetSdk` are 37), build-tools 37.0.0, NDK 28.2.13676358 and CMake (all pinned in `android/build.gradle`). `ANDROID_HOME` must point at the SDK. `minSdk` is 24.
- Gradle 9.4.1 comes from the wrapper; Kotlin is 2.3.21.
- For the call test: two Android phones, camera and microphone, on one Wi-Fi network or one phone's hotspot. Emulators work for a smoke test but are not a substitute.
- `ios/` is leftover from the React Native template. The app is Android-only and iOS is not supported.

## Setup and run

```sh
npm ci
npm start                 # Metro, for debug builds
npm run android           # builds and installs the debug app on a connected device or emulator
```

A debug build loads its JavaScript from Metro. With a phone connected over USB, run `adb reverse tcp:8081 tcp:8081`. For the two-phone test the release APK is simpler because it embeds the JS bundle.

### Build the APKs

```sh
cd android
./gradlew assembleDebug     # android/app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease   # android/app/build/outputs/apk/release/ (two APKs, below)
adb install -r app/build/outputs/apk/release/app-arm64-v8a-release.apk
```

`assembleRelease` produces two APKs in `android/app/build/outputs/apk/release/`:

| File | ABIs | Size | Install on |
| --- | --- | --- | --- |
| `app-arm64-v8a-release.apk` | arm64-v8a | 30 MB (31,378,357 bytes) | Real phones, and emulators on Apple-silicon Macs (arm64 images) |
| `app-universal-release.apk` | armeabi-v7a, arm64-v8a, x86, x86_64 | 98 MB (103,090,414 bytes) | x86_64 emulators (Intel Macs, PCs) and 32-bit phones |

Both embed the Hermes bundle, are minified (R8 and resource shrinking, see [Dependencies](#dependencies)) and are signed with the debug keystore (`android/app/debug.keystore`), so they are suitable for testing only. The two are built from the same code and differ only in the native libraries they carry (`splits { abi }` with `universalApk true` in `android/app/build.gradle`; the universal APK carries every ABI in `reactNativeArchitectures`). Both pass `zipalign -c -P 16 -v 4`, and the native libraries are stored uncompressed.

### Run the checks

```sh
npm test                    # Jest (66 tests)
npx tsc --noEmit
npm run lint
cd android
./gradlew testDebugUnitTest # Kotlin JVM tests (101 tests)
./gradlew lintDebug
```

## Testing on two phones

1. Install the APK on both phones and connect both to the same Wi-Fi network, or connect one to the other's hotspot. Client isolation ("AP isolation") must be off, and guest networks usually block device-to-device traffic (see [limitations](#known-limitations-and-unresolved-issues)).
2. **Phone A:** open Cove, tap **Host a call**, and grant the permissions: camera, microphone, notifications (Android 13+) and, on Android 17 (API 37), local network access. The lobby shows the room ID, the LAN address and the port (47800 unless taken).
3. **Phone B:** tap **Join a call**, grant the same permissions. Host A appears in the list (found over NSD, room ID included). Tap it to join. If it does not appear (some networks drop mDNS), tap **Enter address manually** and type A's IPv4 address, the port and the 6-character room ID shown on A.
4. On B tap **Start video call**. A rings with an incoming-call screen: **Accept** or **Decline**. On accept both show remote video full screen and a local preview.
5. Try mic, camera, camera switch and the audio route controls, end the call from either side, press Home during a call (the call continues in picture-in-picture), or switch Wi-Fi off for a few seconds to see reconnection.
6. With A in the background or its screen locked, call from B again: A shows a call notification (full screen on a locked phone) with **Decline** and **Accept**. The ongoing notification of either phone stops hosting, leaves the room or ends the call. Swiping Cove away from recents ends the session, and the other phone is told.

If a permission is denied, the app shows a card explaining why it is needed with a retry button; after "don't ask again" it offers to open the system Settings and continues by itself when you return with the permission granted.

Debug builds also include a broadcast receiver so a device can be driven without the UI (results are logged under the `CoveCall` tag). It is not part of the release APK.

```sh
adb shell am broadcast -n com.localcall/com.localcall.call.debug.CallDebugReceiver --es cmd host --es name Alice
adb shell am broadcast -n com.localcall/com.localcall.call.debug.CallDebugReceiver --es cmd join --es ip 10.0.2.2 --ei port 47800 --es room ABC234
# other commands: stophost accept reject discover stopdiscover leave call end mic cam switch
#                 speaker (--ez on true|false) route (--es route speaker|earpiece|wired|bluetooth)
#                 pip state shutdown focus (--es action steal|return)
```

On emulators: two emulators see each other through NSD. Whether TCP/UDP gets through between them depends on the emulator's virtual Wi-Fi being up. When it is up, signaling and media go directly between the emulators (for example 10.0.2.16 and 10.0.2.17). When it is not, host on emulator A and run `adb -s <A> forward tcp:47800 tcp:47800`, then join from emulator B at `10.0.2.2:47800`. Signaling works this way, but media only flows once the Wi-Fi link works.

## Project structure

```
App.tsx, index.js            entry; App renders the navigator
src/specs/                   Codegen specs: NativeCoveCall.ts (TurboModule), CoveVideoViewNativeComponent.ts (Fabric)
src/core/                    callStore (zustand mirror of native state), native.ts (module wrapper), types, validation
src/screens/, src/components/, src/navigation/, src/theme/   UI; routes.ts maps phase + mode to a screen
src/permissions/             permission gate (camera, microphone, local network, notifications)
android/app/src/main/java/com/localcall/
  MainActivity.kt            single-task activity; keeps React rendering in picture-in-picture
  call/                      CallController (state machine), AudioRoutes, Protocol, CallPorts, TurboModule, package
  call/platform/             CoveCallEngine (wires the controller to Android on one thread), CallActivityBridge
                             (window flags, picture-in-picture), IncomingCallNotifier, CallActionReceiver
  call/webrtc/               WebRtcMediaEngine, WebRtcRuntime, VideoSinkRegistry
  call/view/                 CoveVideoView, view manager
  localpeer/                 SignalingTransport/Connection (TCP), NsdController, NetworkMonitor,
                             CallAudioController, CallRinger, CallForegroundService, ControlLoop
android/app/src/debug/       debug-only adb receiver
android/app/src/test/        101 JVM tests
docs/                        architecture, protocol, lifecycle
```

## Dependencies

No cloud service, Firebase, Supabase, STUN/TURN server or third-party calling service is used. The only network traffic is between the two phones. Versions are exact as pinned in `package.json` and `android/app/build.gradle`.

**JavaScript runtime dependencies**

| Package | Version | Used for |
|---|---|---|
| react | 19.3.0 | UI |
| react-native | 0.89.1 | Runtime, New Architecture (TurboModule, Fabric) |
| @react-navigation/native | 7.5.3 | Navigation container |
| @react-navigation/native-stack | 7.21.2 | Native stack navigator |
| react-native-screens | 4.31.0 | Native screens (navigation dependency) |
| react-native-safe-area-context | 5.11.1 | Insets |
| zustand | 5.1.0 | UI store mirroring native state |

Development: TypeScript 6, Jest 29 with `@react-native/jest-preset`, ESLint 8 with `@react-native/eslint-config`, Prettier 2.8.8, `react-test-renderer`, React Native CLI 21.1.2 and the `@react-native/*` Babel, Metro and TypeScript presets (see `package.json`).

**Android dependencies** (`android/app/build.gradle`)

| Dependency | Version | Used for |
|---|---|---|
| com.facebook.react:react-android | set by the RN Gradle plugin (0.89.1) | React Native on Android |
| com.facebook.react:hermes-android | set by the RN Gradle plugin | JS engine (`hermesEnabled=true`; the JSC fallback is declared but not used) |
| androidx.core:core | 1.17.0 | `ServiceCompat`, `NotificationCompat` (including `CallStyle`) for the session service and the incoming-call notification |
| org.jitsi:webrtc | 155.0.1 | libwebrtc (M155) used directly from Kotlin: peer connection, Camera2 capturer, audio device module, `SurfaceViewRenderer` |
| junit:junit (test) | 4.13.2 | JVM unit tests |
| org.json:json (test) | 20261213 | Real `org.json` for JVM tests of the protocol codec |

Build tooling: Gradle 9.4.1, Kotlin 2.3.21, NDK 28.2.13676358, build-tools 37.0.0.

Release builds are minified with R8 and resource shrinking (`minifyEnabled` and `shrinkResources` in `android/app/build.gradle`); debug builds are not. The keep rules are in `android/app/proguard-rules.pro`. The libwebrtc AAR ships no consumer rules, and its native code finds Java classes and methods by name, so `org.webrtc.**` and `org.jni_zero.**` are kept whole (without `org.jni_zero.**` the call setup aborts with `ClassNotFoundException: org.jni_zero.JniZero`). React Native's own consumer rules cover the TurboModule, `@ReactProp` and `@DoNotStrip` classes; the file adds the Codegen specs (`com.localcall.specs.**`), `@ReactModule` classes and `@ReactMethod` methods. Nothing else in the app is reached by reflection or by name from native code. After a change to dependencies or rules, re-run a full call on the release APK (host, join, call, accept, mute, camera, flip, picture-in-picture, end, and the incoming-call notification) before trusting the build.

## Known limitations and unresolved issues

**Not yet verified**

- Physical-device testing and the screen recording are pending (see Status). Items without recorded verification in the coverage tables (two-way audio, camera switching, microphone mute on the emulators) remain open until then.
- The ringtone, ringback and vibration were checked through `dumpsys` (a started player with the expected usage, a running vibration) and not by ear or by hand. Earpiece, wired and Bluetooth routing could not be exercised: both emulator images report the loudspeaker only. Picture-in-picture through `onUserLeaveHint` (API 26 to 30) was not run.

**Connectivity** (reasoning in [docs/architecture.md](docs/architecture.md#connectivity-limitations))

- Same subnet only. No STUN/TURN, so there is no NAT traversal: the phones must reach each other directly. Routers or guest networks with client isolation, and VPNs that capture local traffic, will break it.
- IPv4 only for discovery, display and manual entry. Media uses UDP only (TCP ICE candidates are disabled), so a firewall that blocks UDP between the phones breaks media even though signaling works.
- One client per host: a second device gets `busy`.
- NSD depends on mDNS being allowed on the network; manual entry is the fallback.
- Wi-Fi hotspot mode is best effort (the host address on its own hotspot interface is detected by interface name) and untested.
- Signaling is unauthenticated and unencrypted. The room ID is a weak shared secret. WebRTC media is encrypted with DTLS-SRTP, but the DTLS fingerprints travel over this signaling channel, so an active attacker on the LAN could interpose.

**Lifecycle and behaviour**

- **The session service uses the `connectedDevice` type outside calls.** A room is a live connection to another device, which is what that type covers; `dataSync` has a daily time limit on Android 15+, `specialUse` needs a justification at Play review, and `phoneCall` requires a `ConnectionService`. OEM battery managers may still stop a background app; that was not tested.
- **Camera and microphone service types need the app in front when they are added.** A call always starts from the visible app (Start video call, Accept in the app, or the notification's Accept, which opens the activity first), so this holds. If the types are refused anyway, the session keeps running with `connectedDevice`, an `error` notice is shown, and they are requested again on the next foreground.
- **Swipe-away ends the session.** `onTaskRemoved` runs the same shutdown as leaving: the peer receives `call-end` (if a call was up) and `leave`, and the service stops. The UI store does not start browsing again in the background, so no NSD discovery is left running. Run on the emulators for a host in a call and for a joined client. The service stays in the foreground until the engine has done that (at most 5 s), because Android kills the process of a removed task unless it runs a foreground service; stopping it at once got the process killed before `leave` was sent.
- **A denied full-screen intent** (Android 14+ lets the user revoke it) leaves only a heads-up notification, and the screen of a locked phone stays off. Accept from the lock screen then asks for the PIN first. Both were run on an emulator.
- **Do Not Disturb is left to the system.** The ringtone uses the ringtone stream, which the system mutes; our own vibration only checks the ringer mode. Not verified with Do Not Disturb on.
- **Picture-in-picture keeps React Native resumed.** React Native pauses Fabric mounting when the activity pauses, which froze the small window, so `MainActivity` resumes React itself while in picture-in-picture and pauses it in `onStop`. This relies on `ReactActivityDelegate.onResume`/`onPause` and should be rechecked when React Native is upgraded. A call that ends in picture-in-picture moves the task to the back; dismissing the window keeps the call running.
- **"Unanswered" is inferred.** `call-cancel` carries no reason. The host shows `call-unanswered` when the ring lasted at least 44 s (the 45 s timeout minus 1 s of tolerance); otherwise it shows `call-cancelled`.
- **If the reconnect window runs out while the room socket is still up** (only the media path failed), the call ends with `call-failed` and both devices stay `joined`. They do not leave the room.
- **Mic and camera choices last for one call and its reconnects.** The next call starts with both on.
- **During an audio interruption** (another app takes audio focus, or a phone call comes in), capture and playout stop. The `media` message tells the peer `mic: false`. The snapshot's `micEnabled` keeps the user's own choice.
- **The audio mode can be reset by Android.** It resets `MODE_IN_COMMUNICATION` to normal about 6 s after its owner stops playing and recording. The caller's ringback is therefore a Java `AudioTrack`, which counts as playing (a `ToneGenerator` does not), so the mode and route hold through the ring; this was observed on the API 35 emulator. The engine also sets the mode again when media flows and when focus comes back.
- **`disconnectFromHost()` during `connecting`** cancels the attempt. The pending `connectToHost()` promise rejects with `E_STATE` ("Connection attempt cancelled"), which the UI ignores.
- **`switchCamera()` can reject with `E_MEDIA`**, an extra code that is not in the spec, when the camera switch itself fails.
- **Audio routing is tested with the loudspeaker only.** On API 31+ a route is a `setCommunicationDevice` call with a device from `availableCommunicationDevices`; below 31 the speakerphone flag, Bluetooth SCO (`startBluetoothSco`) and the system's own wired-headset routing are used. A route the user picked holds until its device goes away; then the default order (Bluetooth, wired, speaker) applies again. `BLUETOOTH_CONNECT` is not requested: the communication-device and SCO APIs used here carry no permission requirement in the SDK, and the app never reads Bluetooth device names or addresses. Not tested with an earpiece, a wired headset or a Bluetooth headset.
- **A JS reload (debug) or app teardown calls the module's `invalidate()`, which ends any call.**
- Fixed capture format (640x480 at 24 fps); no adaptive resolution or bitrate tuning.

**Build and packaging**

- The release APKs are signed with the debug keystore. They are a test artifact, not a store build.
- 16 KB page-size support is documented for the 64-bit native libraries of the pinned libwebrtc build (see the comment in `android/app/build.gradle`); the 32-bit ABIs are not covered by that statement and do not need it.
- `ios/` is untouched template code.

