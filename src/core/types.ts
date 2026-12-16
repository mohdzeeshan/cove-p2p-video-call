/**
 * UI-facing types: the narrowed view of what the native CoveCall module
 * reports (src/specs/NativeCoveCall.ts documents every field and phase).
 * The UI reads `CallUiState` from the store and calls `CallUiActions`;
 * nothing else in the UI talks to native.
 */

export type Role = 'host' | 'client';

export type AudioRoute = 'speaker' | 'earpiece' | 'wired' | 'bluetooth';

export type Phase =
  | 'idle'
  | 'hosting'
  | 'connecting'
  | 'joined'
  | 'outgoing'
  | 'incoming'
  | 'negotiating'
  | 'inCall'
  | 'reconnecting';

export type NoticeKind =
  | 'call-rejected'
  | 'call-cancelled'
  | 'call-unanswered'
  | 'call-ended-local'
  | 'call-ended-remote'
  | 'call-failed'
  | 'peer-joined'
  | 'peer-left'
  | 'server-stopped'
  | 'connection-lost'
  | 'reconnected'
  | 'audio-interrupted'
  | 'audio-resumed'
  | 'error';

export type Notice = {
  /** Local, increasing id so the UI can key and dismiss notices. */
  id: number;
  kind: NoticeKind;
  message: string;
  durationMs: number;
};

export type DiscoveredHost = {
  serviceName: string;
  address: string;
  port: number;
  roomId: string;
};

/** Mirror of the native snapshot, with enums narrowed. */
export type Snapshot = {
  role: Role | null;
  phase: Phase;
  roomId: string;
  serviceName: string;
  localAddress: string;
  port: number;
  peerName: string;
  peerAddress: string;
  micEnabled: boolean;
  cameraEnabled: boolean;
  speakerOn: boolean;
  facing: 'front' | 'back';
  hasLocalVideo: boolean;
  hasRemoteVideo: boolean;
  remoteCameraEnabled: boolean;
  remoteMicEnabled: boolean;
  audioInterrupted: boolean;
  networkAvailable: boolean;
  callActive: boolean;
  callStartedAtMs: number;
  audioRoute: AudioRoute;
  availableAudioRoutes: AudioRoute[];
  pictureInPicture: boolean;
};

export type CallUiState = Snapshot & {
  /**
   * Which flow the user picked on Home. Native role is '' while idle, so the
   * UI needs its own memory of "I am browsing for hosts" vs "nothing".
   * null: Home. 'host': host flow. 'client': discovery/join flow.
   */
  mode: Role | null;
  /** Client: hosts currently visible via NSD. */
  hosts: DiscoveredHost[];
  /** Client: discovery is running. */
  discovering: boolean;
  /** Most recent one-shot notice not yet dismissed, or null. */
  notice: Notice | null;
  /** Summary of the last finished call for the "call ended" sheet, or null. */
  lastCall: {kind: NoticeKind; peerName: string; durationMs: number} | null;
  /** A native action is in flight (disable the button that started it). */
  busy: boolean;
};

/**
 * Actions never throw. A failure becomes a `notice` of kind 'error' (or the
 * specific kind) and the state follows whatever native reports.
 * Precondition for host/join/call actions: the UI already holds the CAMERA,
 * RECORD_AUDIO and (API 37+) ACCESS_LOCAL_NETWORK permissions.
 */
export type CallUiActions = {
  /** Home -> host flow: start the local server. */
  startHosting(displayName: string): Promise<void>;
  /** Host: stop the server and return Home. */
  stopHosting(): Promise<void>;
  /** Home -> client flow: start discovery. */
  startBrowsing(): Promise<void>;
  /** Client: stop discovery / leave the room and return Home. */
  stopBrowsing(): Promise<void>;
  /** Client: connect and join. `roomId` comes from discovery or manual entry. */
  join(target: {
    address: string;
    port: number;
    roomId: string;
    displayName: string;
  }): Promise<void>;
  /** Client: leave the room but stay in the client flow (back to the host list). */
  leaveRoom(): Promise<void>;
  startCall(): Promise<void>;
  acceptCall(): Promise<void>;
  rejectCall(): Promise<void>;
  endCall(): Promise<void>;
  switchCamera(): void;
  toggleMic(): void;
  toggleCamera(): void;
  toggleSpeaker(): void;
  /** Pick an audio output from `availableAudioRoutes`. */
  setAudioRoute(route: AudioRoute): void;
  /** Ask native to enter Android picture-in-picture (during a call). */
  enterPictureInPicture(): void;
  dismissNotice(): void;
  dismissLastCall(): void;
};

export type CallStore = CallUiState & CallUiActions;

export const initialSnapshot: Snapshot = {
  role: null,
  phase: 'idle',
  roomId: '',
  serviceName: '',
  localAddress: '',
  port: 0,
  peerName: '',
  peerAddress: '',
  micEnabled: true,
  cameraEnabled: true,
  speakerOn: true,
  facing: 'front',
  hasLocalVideo: false,
  hasRemoteVideo: false,
  remoteCameraEnabled: true,
  remoteMicEnabled: true,
  audioInterrupted: false,
  networkAvailable: true,
  callActive: false,
  callStartedAtMs: 0,
  audioRoute: 'speaker',
  availableAudioRoutes: ['speaker'],
  pictureInPicture: false,
};

export const initialUiState: CallUiState = {
  ...initialSnapshot,
  mode: null,
  hosts: [],
  discovering: false,
  notice: null,
  lastCall: null,
  busy: false,
};
