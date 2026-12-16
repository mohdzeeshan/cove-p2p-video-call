/**
 * UI store over the native CoveCall module. Native owns the call; this store
 * mirrors the snapshot it pushes, keeps the little UI memory native does not
 * have (mode, host list, notice, last call) and maps actions to native calls.
 */
import {AppState} from 'react-native';
import {create} from 'zustand';
import {CoveCall} from './native';
import type {CallNotice, CallSnapshot, HostFoundEvent, HostLostEvent, ServerInfo} from './native';
import {
  initialSnapshot,
  type AudioRoute,
  initialUiState,
  type CallStore,
  type CallUiState,
  type NoticeKind,
  type Phase,
  type Role,
  type Snapshot,
} from './types';

const PHASES: readonly Phase[] = [
  'idle',
  'hosting',
  'connecting',
  'joined',
  'outgoing',
  'incoming',
  'negotiating',
  'inCall',
  'reconnecting',
];

const NOTICE_KINDS: readonly NoticeKind[] = [
  'call-rejected',
  'call-cancelled',
  'call-unanswered',
  'call-ended-local',
  'call-ended-remote',
  'call-failed',
  'peer-joined',
  'peer-left',
  'server-stopped',
  'connection-lost',
  'reconnected',
  'audio-interrupted',
  'audio-resumed',
  'error',
];

/** Kinds that describe how a call ended: they feed `lastCall`, not a toast. */
const LAST_CALL_KINDS: readonly NoticeKind[] = [
  'call-rejected',
  'call-cancelled',
  'call-unanswered',
  'call-ended-local',
  'call-ended-remote',
  'call-failed',
  'connection-lost',
];

const DEFAULT_MESSAGES: Partial<Record<NoticeKind, string>> = {
  'peer-joined': 'Someone joined your room',
  'peer-left': 'The other phone left the room',
  'server-stopped': 'The host stopped hosting',
  reconnected: 'Back online',
  'audio-interrupted': 'Call audio paused by another app',
  'audio-resumed': 'Call audio resumed',
  error: 'Something went wrong',
};

export const PERMISSION_MESSAGE = 'Camera and microphone permission is needed for calls';

const AUDIO_ROUTES: readonly AudioRoute[] = ['speaker', 'earpiece', 'wired', 'bluetooth'];
const asRoute = (v: unknown): AudioRoute | null => AUDIO_ROUTES.find(r => r === v) ?? null;

const str = (v: unknown): string => (typeof v === 'string' ? v : '');
const num = (v: unknown): number => (typeof v === 'number' && Number.isFinite(v) ? v : 0);
const bool = (v: unknown, fallback: boolean): boolean => (typeof v === 'boolean' ? v : fallback);

/** Defensive narrowing of the native snapshot: unknown phase -> 'idle'. */
export function narrowSnapshot(raw: Partial<CallSnapshot> | null | undefined): Snapshot {
  const r = raw ?? {};
  const d = initialSnapshot;
  const phase = PHASES.find(p => p === r.phase) ?? 'idle';
  const speakerOn = bool(r.speakerOn, d.speakerOn);
  const listed = Array.isArray(r.availableAudioRoutes)
    ? Array.from(new Set(r.availableAudioRoutes.map(asRoute).filter((x): x is AudioRoute => x !== null)))
    : [];
  const availableAudioRoutes: AudioRoute[] = listed.length > 0 ? listed : ['speaker', 'earpiece'];
  const audioRoute = asRoute(r.audioRoute) ?? (speakerOn ? 'speaker' : 'earpiece');
  const role: Role | null = r.role === 'host' || r.role === 'client' ? r.role : null;
  return {
    role,
    phase,
    roomId: str(r.roomId),
    serviceName: str(r.serviceName),
    localAddress: str(r.localAddress),
    port: num(r.port),
    peerName: str(r.peerName),
    peerAddress: str(r.peerAddress),
    micEnabled: bool(r.micEnabled, d.micEnabled),
    cameraEnabled: bool(r.cameraEnabled, d.cameraEnabled),
    speakerOn,
    facing: r.facing === 'back' ? 'back' : 'front',
    hasLocalVideo: bool(r.hasLocalVideo, false),
    hasRemoteVideo: bool(r.hasRemoteVideo, false),
    remoteCameraEnabled: bool(r.remoteCameraEnabled, true),
    remoteMicEnabled: bool(r.remoteMicEnabled, true),
    audioInterrupted: bool(r.audioInterrupted, false),
    networkAvailable: bool(r.networkAvailable, true),
    callActive: bool(r.callActive, false),
    callStartedAtMs: num(r.callStartedAtMs),
    audioRoute,
    availableAudioRoutes,
    pictureInPicture: bool(r.pictureInPicture, false),
  };
}

function narrowKind(kind: unknown): NoticeKind {
  return NOTICE_KINDS.find(k => k === kind) ?? 'error';
}

/** Error text for a native rejection, or null for errors to ignore silently. */
export function messageForError(e: unknown): {code: string; message: string | null} {
  const err = (e ?? {}) as {code?: unknown; message?: unknown};
  const code = typeof err.code === 'string' ? err.code : '';
  const raw = typeof err.message === 'string' && err.message ? err.message : '';
  switch (code) {
    case 'E_ROOM':
      return {code, message: 'Wrong room ID'};
    case 'E_BUSY':
      return {code, message: 'That host already has another phone in its room'};
    case 'E_CONNECT':
      return {code, message: 'Could not reach the host'};
    case 'E_PERMISSION':
      return {code, message: PERMISSION_MESSAGE};
    case 'E_VERSION':
      return {code, message: 'The other phone runs an incompatible version of Cove'};
    case 'E_UNAVAILABLE':
      return {code, message: 'Calling is not available in this build'};
    case 'E_STATE':
      return {code, message: null};
    default:
      return {code, message: raw || 'Something went wrong'};
  }
}

// E_PERMISSION on startCall/acceptCall: lets a screen show its permission card.
const permissionListeners = new Set<() => void>();
export function onPermissionDenied(listener: () => void): () => void {
  permissionListeners.add(listener);
  return () => {
    permissionListeners.delete(listener);
  };
}

export function createCallStore() {
  let noticeSeq = 0;
  let inflight = 0;
  let lastPeer = '';
  let gotEvent = false;
  // The user is leaving the session (stopHosting/stopBrowsing): its last snapshots must not
  // bring the mode back.
  let leaving = 0;

  const store = create<CallStore>(() => ({
    ...initialUiState,
    startHosting,
    stopHosting,
    startBrowsing,
    stopBrowsing,
    join,
    leaveRoom,
    startCall: () => run(() => CoveCall.startVideoCall()).then(() => undefined),
    acceptCall: () => run(() => CoveCall.acceptCall()).then(() => undefined),
    rejectCall: () => run(() => CoveCall.rejectCall()).then(() => undefined),
    endCall: () => run(() => CoveCall.endCall()).then(() => undefined),
    switchCamera: () => {
      fire(async () => {
        const facing = await CoveCall.switchCamera();
        set({facing: facing === 'back' ? 'back' : 'front'});
      });
    },
    toggleMic: () => {
      fire(async () => {
        set({micEnabled: await CoveCall.toggleMicrophone()});
      });
    },
    toggleCamera: () => {
      fire(async () => {
        set({cameraEnabled: await CoveCall.toggleCamera()});
      });
    },
    toggleSpeaker: () => {
      fire(async () => {
        const next = !store.getState().speakerOn;
        await CoveCall.setSpeakerOn(next);
        set({speakerOn: next});
      });
    },
    setAudioRoute: route => {
      fire(async () => {
        if (typeof CoveCall.setAudioRoute === 'function') {
          await CoveCall.setAudioRoute(route);
        } else {
          // Old native build: only the speaker/earpiece switch exists.
          await CoveCall.setSpeakerOn(route === 'speaker');
        }
        // The pushed snapshot is authoritative; this keeps the UI snappy meanwhile.
        set({audioRoute: route, speakerOn: route === 'speaker'});
      });
    },
    enterPictureInPicture: () => {
      fire(async () => {
        if (typeof CoveCall.enterPictureInPicture === 'function') {
          await CoveCall.enterPictureInPicture();
        }
      });
    },
    dismissNotice: () => set({notice: null}),
    dismissLastCall: () => set({lastCall: null}),
  }));

  function set(partial: Partial<CallUiState>) {
    store.setState(partial);
  }

  function pushNotice(kind: NoticeKind, message: string, durationMs = 0) {
    set({notice: {id: ++noticeSeq, kind, message, durationMs}});
  }

  function report(e: unknown): string {
    const {code, message} = messageForError(e);
    if (code === 'E_PERMISSION' && permissionListeners.size > 0) {
      permissionListeners.forEach(l => l());
    } else if (message) {
      pushNotice('error', message);
    }
    return code;
  }

  /** Runs a native call with `busy` set; a rejection becomes a notice. Never throws. */
  async function run(fn: () => Promise<unknown>): Promise<{ok: boolean; code: string}> {
    inflight += 1;
    set({busy: true});
    try {
      await fn();
      return {ok: true, code: ''};
    } catch (e) {
      return {ok: false, code: report(e)};
    } finally {
      inflight -= 1;
      set({busy: inflight > 0});
    }
  }

  /** Fire-and-forget (toggles): errors become notices but never `busy`. */
  function fire(fn: () => Promise<void>) {
    fn().catch(report);
  }

  async function beginDiscovery() {
    set({discovering: true, hosts: []});
    const r = await run(() => CoveCall.startDiscovery());
    if (!r.ok && r.code !== 'E_STATE') {
      set({discovering: false});
    }
  }

  async function startHosting(displayName: string) {
    set({mode: 'host', lastCall: null, notice: null});
    const r = await run(async () => {
      const info: ServerInfo = await CoveCall.startLocalServer(displayName);
      const s = store.getState();
      // Fill from the resolved info only what the snapshot has not delivered yet.
      set({
        roomId: s.roomId || str(info?.roomId),
        serviceName: s.serviceName || str(info?.serviceName),
        localAddress: s.localAddress || str(info?.address),
        port: s.port || num(info?.port),
      });
    });
    if (!r.ok && r.code !== 'E_STATE') {
      set({mode: null});
    }
  }

  async function stopHosting() {
    set({mode: null, lastCall: null, hosts: [], discovering: false});
    leaving += 1;
    try {
      await run(() => CoveCall.stopLocalServer());
    } finally {
      leaving -= 1;
    }
  }

  async function startBrowsing() {
    set({mode: 'client', lastCall: null, notice: null});
    await beginDiscovery();
  }

  async function stopBrowsing() {
    set({mode: null, lastCall: null, hosts: [], discovering: false});
    leaving += 1;
    try {
      await run(() => CoveCall.stopDiscovery());
      await run(() => CoveCall.disconnectFromHost());
    } finally {
      leaving -= 1;
    }
  }

  async function join(target: {address: string; port: number; roomId: string; displayName: string}) {
    set({lastCall: null, notice: null, discovering: false, hosts: []});
    CoveCall.stopDiscovery().catch(() => {});
    const r = await run(() =>
      CoveCall.connectToHost(target.address, target.port, target.roomId, target.displayName),
    );
    const s = store.getState();
    if (!r.ok && r.code !== 'E_STATE' && s.mode === 'client' && s.phase === 'idle' && !s.discovering) {
      await beginDiscovery();
    }
  }

  async function leaveRoom() {
    set({lastCall: null});
    await run(() => CoveCall.disconnectFromHost());
    const s = store.getState();
    if (s.mode === 'client' && s.phase === 'idle' && !s.discovering) {
      await beginDiscovery();
    }
  }

  // ---- native -> store ------------------------------------------------------

  function applySnapshot(raw: Partial<CallSnapshot>) {
    const prev = store.getState();
    const next = narrowSnapshot(raw);
    if (next.peerName) {
      lastPeer = next.peerName;
    }
    const patch: Partial<CallUiState> = {...next};
    const sameRoutes =
      prev.availableAudioRoutes.length === next.availableAudioRoutes.length &&
      prev.availableAudioRoutes.every((r, i) => r === next.availableAudioRoutes[i]);
    if (sameRoutes) {
      patch.availableAudioRoutes = prev.availableAudioRoutes; // stable reference for selectors
    }

    // Native owns the session; `mode` only remembers the flow picked on Home while native is
    // idle. Whenever native reports a session, its role decides the flow, so a session this store
    // did not start (a debug command, or a first getState() that lost the race with the first
    // event) still routes to its screen, including after the notification's Accept, not to Home.
    if (leaving === 0 && next.role !== null && next.phase !== 'idle' && prev.mode !== next.role) {
      patch.mode = next.role;
    }
    const mode = patch.mode ?? prev.mode;

    const callBegins = ['outgoing', 'incoming', 'negotiating', 'inCall'].includes(next.phase);
    if (callBegins && prev.phase !== next.phase) {
      patch.lastCall = null;
    }
    if (next.phase !== 'idle') {
      patch.discovering = false;
      patch.hosts = [];
    }

    const unexpectedIdle = prev.phase !== 'idle' && next.phase === 'idle';
    const inBackground = AppState.currentState === 'background';
    let restartDiscovery = false;
    if (unexpectedIdle && mode === 'client' && !inBackground) {
      restartDiscovery = true;
    } else if (unexpectedIdle && mode === 'client') {
      // Ended in the background (the notification's Leave, swiping the app away, a lost
      // connection): nobody is looking at the list, and browsing would keep NSD and a multicast
      // lock running in a process with no session. The app reopens on Home.
      patch.mode = null;
      patch.discovering = false;
      patch.hosts = [];
    } else if (unexpectedIdle && mode === 'host') {
      patch.mode = null;
      patch.discovering = false;
      patch.hosts = [];
      // In the background the likely cause is the user: the notification's Stop button, or
      // swiping the app away. Only an end seen while the app is open is reported as a failure.
      if (prev.notice === null && !inBackground) {
        patch.notice = {id: ++noticeSeq, kind: 'error', message: 'Hosting stopped unexpectedly', durationMs: 0};
      }
    }
    set(patch);
    if (restartDiscovery && !store.getState().discovering) {
      beginDiscovery();
    }
  }

  function onSnapshot(raw: CallSnapshot) {
    gotEvent = true;
    applySnapshot(raw);
  }

  function onNotice(raw: CallNotice) {
    const kind = narrowKind(raw?.kind);
    const durationMs = num(raw?.durationMs);
    if (LAST_CALL_KINDS.includes(kind)) {
      set({
        lastCall: {kind, peerName: store.getState().peerName || lastPeer, durationMs},
      });
      return;
    }
    pushNotice(kind, str(raw?.message) || DEFAULT_MESSAGES[kind] || 'Something went wrong', durationMs);
  }

  function onHostFound(e: HostFoundEvent) {
    const name = str(e?.serviceName);
    if (!name || !store.getState().discovering) {
      return;
    }
    const host = {serviceName: name, address: str(e.address), port: num(e.port), roomId: str(e.roomId)};
    const hosts = store.getState().hosts;
    const i = hosts.findIndex(h => h.serviceName === name);
    set({hosts: i === -1 ? [...hosts, host] : hosts.map((h, j) => (j === i ? host : h))});
  }

  function onHostLost(e: HostLostEvent) {
    const name = str(e?.serviceName);
    set({hosts: store.getState().hosts.filter(h => h.serviceName !== name)});
  }

  /** Subscribes to native events and merges the current snapshot once. */
  function attach(): () => void {
    const subs = [
      CoveCall.onStateChanged(onSnapshot),
      CoveCall.onNotice(onNotice),
      CoveCall.onHostFound(onHostFound),
      CoveCall.onHostLost(onHostLost),
    ];
    CoveCall.getState()
      .then(s => {
        if (!gotEvent) {
          applySnapshot(s);
        }
      })
      .catch(() => {});
    return () => subs.forEach(s => s.remove());
  }

  return {store, attach};
}

const created = createCallStore();
export const useCallStore = created.store;

// Fast Refresh re-evaluates this module: drop the previous module's listeners first.
const g = globalThis as {__coveDetach?: () => void};
g.__coveDetach?.();
g.__coveDetach = created.attach();
