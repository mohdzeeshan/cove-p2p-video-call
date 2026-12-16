/**
 * Codegen spec for the CoveCall TurboModule (Kotlin).
 *
 * Architecture: the whole call lives in native Android. Kotlin owns the local
 * signaling server and client socket, NSD discovery, the signaling protocol
 * (docs/signaling-protocol.md), the WebRTC peer connection, the camera
 * capturer, audio routing/focus, reconnection and the foreground service.
 * React Native is the UI: it calls the methods below, renders
 * <CoveVideoView/> (see CoveVideoViewNativeComponent.ts) and mirrors the
 * state that native pushes through `onStateChanged`.
 *
 * Rules for every method:
 *  - returns quickly; no blocking work on the caller's thread
 *  - is safe to call in any phase: when it does not apply it rejects with
 *    code 'E_STATE' (never crashes, never corrupts state)
 *  - state changes are reported through `onStateChanged`, which always
 *    carries the full snapshot (idempotent for the UI; no event ordering
 *    puzzles). One-shot facts ("call was rejected") go through `onNotice`.
 *
 * String fields that are really enums are documented here and narrowed in
 * src/core/types.ts.
 */
import type {CodegenTypes, TurboModule} from 'react-native';
import {TurboModuleRegistry} from 'react-native';

export type CallSnapshot = {
  /** '' | 'host' | 'client' */
  role: string;
  /**
   * 'idle'          nothing running
   * 'hosting'       host: server up + advertised, no client in the room
   * 'connecting'    client: TCP connect + join in progress
   * 'joined'        both: peer is in the room, no call. Client may start a call.
   * 'outgoing'      client: call requested, waiting for the host to answer
   * 'incoming'      host: a call request is ringing; accept or reject
   * 'negotiating'   call accepted; SDP/ICE in progress, media not yet flowing
   * 'inCall'        media flowing
   * 'reconnecting'  the room connection (and the call, if `callActive`) dropped
   *                 unexpectedly; native is retrying on its own for up to 30 s
   */
  phase: string;
  /** Host: generated room id (6 chars, A-Z2-9 without lookalikes). Client: the room it joined. '' otherwise. */
  roomId: string;
  /** Host: final NSD service name. Client: name of the host it is connected to. */
  serviceName: string;
  /** This device's LAN IPv4 address, '' if none. */
  localAddress: string;
  /** Host: port the signaling server listens on. Client: the host's port. 0 if none. */
  port: CodegenTypes.Int32;
  /** Display name of the other device once it joined, else ''. */
  peerName: string;
  /** Address of the other device once connected, else ''. */
  peerAddress: string;

  micEnabled: boolean;
  cameraEnabled: boolean;
  speakerOn: boolean;
  /** 'front' | 'back' */
  facing: string;
  /** A local video track is being captured (render <CoveVideoView source="local"/>). */
  hasLocalVideo: boolean;
  /** A remote video track is attached (render <CoveVideoView source="remote"/>). */
  hasRemoteVideo: boolean;
  /** What the peer last reported about its own devices (for "camera off"/"muted" badges). */
  remoteCameraEnabled: boolean;
  remoteMicEnabled: boolean;

  /** True while another app (e.g. a phone call) holds audio focus; our mic is muted meanwhile. */
  audioInterrupted: boolean;
  /** False while there is no usable Wi-Fi/hotspot/LAN network. */
  networkAvailable: boolean;
  /** A call exists (outgoing/incoming excluded): true in negotiating, inCall, and in reconnecting if a call was up. */
  callActive: boolean;
  /** Wall-clock ms (Date.now() scale) when the call first reached 'inCall'; 0 when no call. Survives reconnects. */
  callStartedAtMs: number;

  /**
   * Where call audio currently plays: 'speaker' | 'earpiece' | 'wired' | 'bluetooth'.
   * Outside a call this is the route the next call will start with.
   */
  audioRoute: string;
  /**
   * Routes that can be chosen right now, in display order (same values as
   * `audioRoute`). 'earpiece' is absent on devices without one and while a
   * wired headset is plugged in; 'wired'/'bluetooth' appear when connected.
   */
  availableAudioRoutes: ReadonlyArray<string>;
  /** The activity is in Android picture-in-picture mode (show video only, no controls). */
  pictureInPicture: boolean;
};

/**
 * One-shot facts for the UI (toast/banner/summary). `kind`:
 *  'call-rejected'      host declined our call (client)
 *  'call-cancelled'     client cancelled before we answered (host)
 *  'call-unanswered'    nobody answered within 45 s (both)
 *  'call-ended-local'   we ended the call
 *  'call-ended-remote'  the peer ended the call
 *  'call-failed'        negotiation/media failed (message has detail)
 *  'peer-joined'        a client joined the room (host)
 *  'peer-left'          the peer left the room on purpose
 *  'server-stopped'     the host stopped its server (client)
 *  'connection-lost'    reconnect window expired; back to hosting/idle
 *  'reconnected'        the connection (and call, if any) was restored
 *  'audio-interrupted'  another app took audio focus
 *  'audio-resumed'      audio focus returned
 *  'error'              anything else (message has detail)
 */
export type CallNotice = {
  kind: string;
  message: string;
  /** For the call-ended kinds: call length in ms (0 if it never connected). */
  durationMs: number;
};

export type ServerInfo = {
  roomId: string;
  serviceName: string;
  /** LAN IPv4 the client should type when entering the address manually ('' if unknown yet). */
  address: string;
  port: CodegenTypes.Int32;
};

export type HostFoundEvent = {
  /** Unique NSD service name; list key. */
  serviceName: string;
  address: string;
  port: CodegenTypes.Int32;
  /** From the service's TXT record; '' if the host did not publish one. */
  roomId: string;
};

export type HostLostEvent = {
  serviceName: string;
};

export interface Spec extends TurboModule {
  // ---- Host ---------------------------------------------------------------
  /**
   * Start the local signaling server (TCP, preferred port 47800, falling back
   * to any free port), generate a room id and advertise "_cove._tcp" via NSD
   * with the room id in a TXT record. -> phase 'hosting'.
   * Rejects: 'E_STATE' (not idle), 'E_IO', 'E_PERMISSION' (local network).
   * If NSD fails but the socket is up, still resolve (manual IP entry works)
   * and emit an 'error' notice explaining that discovery is unavailable.
   */
  startLocalServer(displayName: string): Promise<ServerInfo>;
  /** Stop advertising, tell a joined client ('server-stopped'), end any call, close the server. -> 'idle'. Idempotent. */
  stopLocalServer(): Promise<void>;
  /** Host, phase 'incoming'. -> 'negotiating'. Rejects 'E_STATE', 'E_PERMISSION' (camera/mic not granted). */
  acceptCall(): Promise<void>;
  /** Host, phase 'incoming'. -> 'joined'; the client gets 'call-rejected'. */
  rejectCall(): Promise<void>;

  // ---- Client -------------------------------------------------------------
  /**
   * Start NSD discovery (restart if running; re-emits onHostFound for hosts
   * still present). Allowed in 'idle' and during client reconnects.
   * Rejects: 'E_STATE', 'E_PERMISSION' (local network), 'E_NSD'.
   */
  startDiscovery(): Promise<void>;
  stopDiscovery(): Promise<void>;
  /**
   * Connect to a host's signaling server and join its room. Resolves once
   * joined (phase 'joined'). `roomId` is required: the host compares it
   * (case-insensitively) with its own and refuses a wrong or empty one.
   * Rejects: 'E_STATE', 'E_CONNECT' (unreachable/timeout), 'E_ROOM' (wrong
   * room id), 'E_BUSY' (host already has a client), 'E_VERSION', 'E_PERMISSION'.
   * A failed connect returns to 'idle'.
   */
  connectToHost(
    ip: string,
    port: CodegenTypes.Int32,
    roomId: string,
    displayName: string,
  ): Promise<void>;
  /** Leave the room on purpose (ends any call first). -> 'idle'. Idempotent. */
  disconnectFromHost(): Promise<void>;
  /**
   * Client, phase 'joined'. Starts the camera/mic (so the caller sees their
   * own preview while ringing) and sends the call request. -> 'outgoing'.
   * Rejects 'E_STATE', 'E_PERMISSION'.
   */
  startVideoCall(): Promise<void>;

  // ---- Call controls (both roles) ----------------------------------------
  /**
   * End or cancel the current call: outgoing (cancel), negotiating, inCall,
   * or reconnecting with a call. Both devices return to 'joined' (the room
   * stays connected) with camera, mic, peer connection, audio mode and the
   * foreground service released. Rejects 'E_STATE' when there is no call.
   */
  endCall(): Promise<void>;
  /** Flip front/back camera. Resolves the new facing ('front' | 'back'). Rejects 'E_STATE', or 'E_MEDIA' if the switch itself fails. */
  switchCamera(): Promise<string>;
  /** Resolves the new micEnabled. Allowed whenever a call exists or is ringing; persists across reconnects. */
  toggleMicrophone(): Promise<boolean>;
  /** Resolves the new cameraEnabled. Stops/starts the capturer, not just the track flag. */
  toggleCamera(): Promise<boolean>;
  /** true: loudspeaker. false: earpiece, or a wired/Bluetooth headset when connected. */
  setSpeakerOn(enabled: boolean): Promise<void>;
  /**
   * Choose where call audio plays; `route` is one of `availableAudioRoutes`.
   * The choice holds until that device disappears (then native falls back:
   * bluetooth > wired > speaker for a video call) or the user picks again.
   * `speakerOn` in the snapshot stays in sync (true only for 'speaker').
   * Rejects 'E_STATE' when the route is not available.
   */
  setAudioRoute(route: string): Promise<void>;
  /**
   * Enter Android picture-in-picture now (only during 'negotiating'/'inCall'/
   * call reconnect). Native also enters it by itself when the user leaves the
   * app during a call. Rejects 'E_STATE' when there is no call or the device
   * does not support it.
   */
  enterPictureInPicture(): Promise<void>;

  // ---- Common -------------------------------------------------------------
  /** Current snapshot (the UI calls this once on mount, then follows onStateChanged). */
  getState(): Promise<CallSnapshot>;
  /** Release everything, whatever the role or phase. -> 'idle'. Idempotent. */
  shutdown(): Promise<void>;

  // ---- Events -------------------------------------------------------------
  readonly onStateChanged: CodegenTypes.EventEmitter<CallSnapshot>;
  readonly onNotice: CodegenTypes.EventEmitter<CallNotice>;
  readonly onHostFound: CodegenTypes.EventEmitter<HostFoundEvent>;
  readonly onHostLost: CodegenTypes.EventEmitter<HostLostEvent>;
}

export default TurboModuleRegistry.getEnforcing<Spec>('CoveCall');
