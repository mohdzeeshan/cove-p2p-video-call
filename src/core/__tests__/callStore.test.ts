type Handler<T> = (e: T) => void;
const handlers: Record<string, Handler<any>> = {};
const removed: string[] = [];

jest.mock('../native', () => {
  const noSub = () => ({remove: () => {}});
  return {
    nativeAvailable: true,
    CoveCall: {
      onStateChanged: jest.fn(noSub),
      onNotice: jest.fn(noSub),
      onHostFound: jest.fn(noSub),
      onHostLost: jest.fn(noSub),
      getState: jest.fn(() => Promise.resolve(null)),
    },
  };
});

import {AppState} from 'react-native';
import {createCallStore, messageForError, narrowSnapshot, PERMISSION_MESSAGE, onPermissionDenied} from '../callStore';
import {routeFor} from '../../navigation/routes';

const mockNative = (jest.requireMock('../native') as {CoveCall: Record<string, jest.Mock>}).CoveCall;
function sub(name: string) {
  return jest.fn((h: Handler<any>) => {
    handlers[name] = h;
    return {remove: () => removed.push(name)};
  });
}

const snap = (over: Record<string, unknown> = {}) => ({
  role: '',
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
  ...over,
});

const ok = () => jest.fn().mockResolvedValue(undefined);
const fail = (code: string, message = 'boom') =>
  jest.fn().mockRejectedValue(Object.assign(new Error(message), {code}));

const tick = () => new Promise<void>(r => setImmediate(r));

function setup(initial = snap()) {
  for (const k of Object.keys(mockNative)) {
    delete mockNative[k];
  }
  Object.assign(mockNative, {
    startLocalServer: jest
      .fn()
      .mockResolvedValue({roomId: 'ABC234', serviceName: 'Pixel', address: '10.0.0.2', port: 47800}),
    stopLocalServer: ok(),
    acceptCall: ok(),
    rejectCall: ok(),
    startDiscovery: ok(),
    stopDiscovery: ok(),
    connectToHost: ok(),
    disconnectFromHost: ok(),
    startVideoCall: ok(),
    endCall: ok(),
    switchCamera: jest.fn().mockResolvedValue('back'),
    toggleMicrophone: jest.fn().mockResolvedValue(false),
    toggleCamera: jest.fn().mockResolvedValue(false),
    setSpeakerOn: ok(),
    setAudioRoute: ok(),
    enterPictureInPicture: ok(),
    getState: jest.fn().mockResolvedValue(initial),
    shutdown: ok(),
    onStateChanged: sub('state'),
    onNotice: sub('notice'),
    onHostFound: sub('found'),
    onHostLost: sub('lost'),
  });
  const {store, attach} = createCallStore();
  const detach = attach();
  return {store, detach};
}

describe('narrowSnapshot', () => {
  it('maps unknown phase to idle and "" role to null', () => {
    const s = narrowSnapshot({phase: 'warp', role: '', facing: 'sideways'} as never);
    expect(s.phase).toBe('idle');
    expect(s.role).toBeNull();
    expect(s.facing).toBe('front');
  });
  it('keeps valid values and defaults missing ones', () => {
    const s = narrowSnapshot({phase: 'inCall', role: 'client', port: 47800, facing: 'back'} as never);
    expect(s).toMatchObject({phase: 'inCall', role: 'client', port: 47800, facing: 'back', micEnabled: true});
    expect(narrowSnapshot(null).phase).toBe('idle');
  });
});

describe('narrowSnapshot audio routes and PiP', () => {
  it('derives route from speakerOn and defaults routes/PiP when fields are missing', () => {
    expect(narrowSnapshot({speakerOn: true} as never)).toMatchObject({
      audioRoute: 'speaker',
      availableAudioRoutes: ['speaker', 'earpiece'],
      pictureInPicture: false,
    });
    expect(narrowSnapshot({speakerOn: false} as never).audioRoute).toBe('earpiece');
  });
  it('drops unknown routes, dedupes, and falls back on invalid lists', () => {
    const s = narrowSnapshot({
      audioRoute: 'bluetooth',
      availableAudioRoutes: ['speaker', 'hdmi', 'bluetooth', 'speaker', 7],
      pictureInPicture: true,
    } as never);
    expect(s).toMatchObject({audioRoute: 'bluetooth', availableAudioRoutes: ['speaker', 'bluetooth'], pictureInPicture: true});
    expect(narrowSnapshot({availableAudioRoutes: 'speaker'} as never).availableAudioRoutes).toEqual(['speaker', 'earpiece']);
    expect(narrowSnapshot({availableAudioRoutes: ['x']} as never).availableAudioRoutes).toEqual(['speaker', 'earpiece']);
    expect(narrowSnapshot({audioRoute: 'tin-can', speakerOn: false} as never).audioRoute).toBe('earpiece');
  });
});

describe('audio route and PiP actions', () => {
  it('setAudioRoute calls native and updates state', async () => {
    const {store} = setup();
    store.getState().setAudioRoute('bluetooth');
    await tick();
    expect(mockNative.setAudioRoute).toHaveBeenCalledWith('bluetooth');
    expect(store.getState().audioRoute).toBe('bluetooth');
  });
  it('falls back to setSpeakerOn on an old native build', async () => {
    const {store} = setup();
    delete mockNative.setAudioRoute;
    store.getState().setAudioRoute('earpiece');
    await tick();
    expect(mockNative.setSpeakerOn).toHaveBeenCalledWith(false);
    expect(store.getState()).toMatchObject({audioRoute: 'earpiece', speakerOn: false});
    expect(store.getState().notice).toBeNull();
  });
  it('ignores E_STATE and never throws', async () => {
    const {store} = setup();
    mockNative.setAudioRoute = fail('E_STATE');
    mockNative.enterPictureInPicture = fail('E_STATE');
    store.getState().setAudioRoute('speaker');
    store.getState().enterPictureInPicture();
    await tick();
    expect(store.getState().notice).toBeNull();
  });
  it('enterPictureInPicture calls native, and no-ops when missing', async () => {
    const {store} = setup();
    store.getState().enterPictureInPicture();
    await tick();
    expect(mockNative.enterPictureInPicture).toHaveBeenCalledTimes(1);
    delete mockNative.enterPictureInPicture;
    expect(() => store.getState().enterPictureInPicture()).not.toThrow();
    await tick();
    expect(store.getState().notice).toBeNull();
  });
});

describe('snapshot merge', () => {
  it('subscribes once and merges getState', async () => {
    const {store} = setup(snap({role: 'host', phase: 'hosting', roomId: 'ABC234', port: 47800}));
    await tick();
    expect(mockNative.onStateChanged).toHaveBeenCalledTimes(1);
    expect(mockNative.getState).toHaveBeenCalledTimes(1);
    expect(store.getState()).toMatchObject({phase: 'hosting', roomId: 'ABC234', mode: 'host'});
  });
  it('ignores a stale getState when an event arrived first', async () => {
    const {store} = setup(snap({role: 'host', phase: 'hosting'}));
    handlers.state(snap());
    await tick();
    expect(store.getState().phase).toBe('idle');
  });
  it('adopts the native role when a session starts outside the store', () => {
    const {store} = setup();
    handlers.state(snap({role: 'host', phase: 'incoming', peerName: 'Maya'}));
    expect(store.getState().mode).toBe('host');
    handlers.state(snap({role: 'host', phase: 'negotiating', peerName: 'Maya', callActive: true}));
    expect(routeFor(store.getState())).toBe('Call');
  });
  it('restores the mode from an event that beats getState (fresh surface during a call)', async () => {
    const {store} = setup(snap({role: 'host', phase: 'incoming'}));
    handlers.state(snap({role: 'host', phase: 'inCall', callActive: true}));
    await tick();
    expect(store.getState()).toMatchObject({mode: 'host', phase: 'inCall'});
    expect(routeFor(store.getState())).toBe('Call');
  });
  it('detach removes subscriptions', () => {
    const {detach} = setup();
    detach();
    expect(removed).toEqual(expect.arrayContaining(['state', 'notice', 'found', 'lost']));
  });
});

describe('hosts', () => {
  it('dedupes by serviceName, removes on lost, clears on stop', async () => {
    const {store} = setup();
    await store.getState().startBrowsing();
    handlers.found({serviceName: 'A', address: '1.1.1.1', port: 1, roomId: 'R1'});
    handlers.found({serviceName: 'B', address: '1.1.1.2', port: 2, roomId: ''});
    handlers.found({serviceName: 'A', address: '1.1.1.9', port: 1, roomId: 'R1'});
    expect(store.getState().hosts.map(h => h.address)).toEqual(['1.1.1.9', '1.1.1.2']);
    handlers.lost({serviceName: 'B'});
    expect(store.getState().hosts).toHaveLength(1);
    await store.getState().stopBrowsing();
    expect(store.getState().hosts).toEqual([]);
    expect(store.getState().discovering).toBe(false);
  });
  it('ignores hosts when not discovering', () => {
    const {store} = setup();
    handlers.found({serviceName: 'A', address: '1.1.1.1', port: 1, roomId: 'R1'});
    expect(store.getState().hosts).toEqual([]);
  });
});

describe('mode transitions', () => {
  it('startHosting sets host, stopHosting clears', async () => {
    const {store} = setup();
    await store.getState().startHosting('Pixel');
    expect(store.getState().mode).toBe('host');
    expect(store.getState().port).toBe(47800);
    await store.getState().stopHosting();
    expect(store.getState().mode).toBeNull();
    expect(mockNative.stopLocalServer).toHaveBeenCalled();
  });
  it('failed startHosting returns to null with a notice', async () => {
    const {store} = setup();
    mockNative.startLocalServer = fail('E_IO', 'No socket');
    await store.getState().startHosting('Pixel');
    expect(store.getState().mode).toBeNull();
    expect(store.getState().notice?.message).toBe('No socket');
  });
  it('startBrowsing sets client and starts discovery', async () => {
    const {store} = setup();
    await store.getState().startBrowsing();
    expect(store.getState()).toMatchObject({mode: 'client', discovering: true});
    expect(mockNative.startDiscovery).toHaveBeenCalledTimes(1);
  });
  it('client stays client and restarts discovery on unexpected idle', async () => {
    const {store} = setup();
    await store.getState().startBrowsing();
    handlers.state(snap({role: 'client', phase: 'joined', peerName: 'Maya'}));
    expect(store.getState().discovering).toBe(false);
    handlers.state(snap());
    await tick();
    expect(store.getState().mode).toBe('client');
    expect(store.getState().discovering).toBe(true);
    expect(mockNative.startDiscovery).toHaveBeenCalledTimes(2);
  });
  it('host whose server died goes to null with a notice', async () => {
    const {store} = setup();
    await store.getState().startHosting('Pixel');
    handlers.state(snap({role: 'host', phase: 'hosting'}));
    handlers.state(snap());
    expect(store.getState().mode).toBeNull();
    expect(store.getState().notice?.kind).toBe('error');
  });
  it('host stopping on purpose gets no notice', async () => {
    const {store} = setup();
    await store.getState().startHosting('Pixel');
    handlers.state(snap({role: 'host', phase: 'hosting'}));
    await store.getState().stopHosting();
    handlers.state(snap());
    expect(store.getState().notice).toBeNull();
  });
  it('a snapshot that arrives while stopping does not bring the mode back', async () => {
    const {store} = setup();
    await store.getState().startHosting('Pixel');
    handlers.state(snap({role: 'host', phase: 'joined', peerName: 'Maya'}));
    mockNative.stopLocalServer = jest.fn(async () => {
      handlers.state(snap({role: 'host', phase: 'joined', peerName: 'Maya'}));
    });
    await store.getState().stopHosting();
    expect(store.getState().mode).toBeNull();
    handlers.state(snap());
    expect(store.getState().notice).toBeNull();
  });
  it('host session ended while the app is in the background gets no failure notice', async () => {
    const {store} = setup();
    await store.getState().startHosting('Pixel');
    handlers.state(snap({role: 'host', phase: 'hosting'}));
    const appState = AppState as unknown as {currentState: unknown};
    const saved = appState.currentState;
    appState.currentState = 'background';
    try {
      handlers.state(snap());
    } finally {
      appState.currentState = saved;
    }
    expect(store.getState()).toMatchObject({mode: null, notice: null});
    expect(routeFor(store.getState())).toBe('Home');
  });
  it('client session ended in the background does not search again', async () => {
    const {store} = setup();
    await store.getState().startBrowsing();
    handlers.state(snap({role: 'client', phase: 'joined'}));
    expect(mockNative.startDiscovery).toHaveBeenCalledTimes(1);
    const appState = AppState as unknown as {currentState: unknown};
    const saved = appState.currentState;
    appState.currentState = 'background';
    try {
      handlers.state(snap());
      await tick();
    } finally {
      appState.currentState = saved;
    }
    expect(mockNative.startDiscovery).toHaveBeenCalledTimes(1);
    expect(store.getState()).toMatchObject({mode: null, discovering: false});
    expect(routeFor(store.getState())).toBe('Home');
  });
  it('leaveRoom keeps client mode and searches again', async () => {
    const {store} = setup();
    await store.getState().startBrowsing();
    handlers.state(snap({role: 'client', phase: 'joined'}));
    await store.getState().leaveRoom();
    handlers.state(snap());
    await tick();
    expect(mockNative.disconnectFromHost).toHaveBeenCalled();
    expect(store.getState()).toMatchObject({mode: 'client', discovering: true});
  });
});

describe('action error mapping', () => {
  const cases: Array<[string, string | null]> = [
    ['E_ROOM', 'Wrong room ID'],
    ['E_BUSY', 'That host already has another phone in its room'],
    ['E_CONNECT', 'Could not reach the host'],
    ['E_PERMISSION', PERMISSION_MESSAGE],
    ['E_STATE', null],
    ['E_WHATEVER', 'boom'],
  ];
  it.each(cases)('%s', async (code, message) => {
    const {store} = setup();
    await store.getState().startBrowsing();
    mockNative.connectToHost = fail(code);
    await store.getState().join({address: '1.2.3.4', port: 1, roomId: 'ABC234', displayName: 'me'});
    expect(store.getState().notice?.message ?? null).toBe(message);
    expect(store.getState().busy).toBe(false);
  });
  it('failed join resumes discovery in client mode', async () => {
    const {store} = setup();
    await store.getState().startBrowsing();
    mockNative.connectToHost = fail('E_CONNECT');
    await store.getState().join({address: '1.2.3.4', port: 1, roomId: 'ABC234', displayName: 'me'});
    expect(store.getState()).toMatchObject({mode: 'client', discovering: true});
  });
  it('sets busy while in flight and never throws', async () => {
    const {store} = setup();
    let release: () => void = () => {};
    mockNative.startVideoCall = jest.fn(() => new Promise<void>(r => (release = r)));
    const p = store.getState().startCall();
    expect(store.getState().busy).toBe(true);
    release();
    await p;
    expect(store.getState().busy).toBe(false);
    mockNative.endCall = fail('E_STATE');
    await expect(store.getState().endCall()).resolves.toBeUndefined();
  });
  it('E_PERMISSION notifies listeners instead of a toast', async () => {
    const {store} = setup();
    const l = jest.fn();
    const off = onPermissionDenied(l);
    mockNative.startVideoCall = fail('E_PERMISSION');
    await store.getState().startCall();
    off();
    expect(l).toHaveBeenCalled();
    expect(store.getState().notice).toBeNull();
  });
  it('messageForError handles junk', () => {
    expect(messageForError(undefined).message).toBe('Something went wrong');
  });
});

describe('notices and lastCall', () => {
  it('captures lastCall with the peer name remembered before it cleared', () => {
    const {store} = setup();
    handlers.state(snap({role: 'client', phase: 'inCall', peerName: 'Maya', callActive: true}));
    handlers.state(snap({role: 'client', phase: 'joined', peerName: ''}));
    handlers.notice({kind: 'call-ended-remote', message: '', durationMs: 134000});
    expect(store.getState().lastCall).toEqual({kind: 'call-ended-remote', peerName: 'Maya', durationMs: 134000});
    expect(store.getState().notice).toBeNull();
  });
  it.each(['call-rejected', 'call-unanswered', 'call-failed', 'connection-lost', 'call-ended-local'])(
    '%s goes to lastCall',
    kind => {
      const {store} = setup();
      handlers.notice({kind, message: 'x', durationMs: 0});
      expect(store.getState().lastCall?.kind).toBe(kind);
    },
  );
  it('informational kinds become notices; unknown kinds become errors', () => {
    const {store} = setup();
    handlers.notice({kind: 'peer-joined', message: 'Maya joined', durationMs: 0});
    expect(store.getState().notice).toMatchObject({kind: 'peer-joined', message: 'Maya joined'});
    const firstId = store.getState().notice!.id;
    handlers.notice({kind: 'zzz', message: '', durationMs: 0});
    expect(store.getState().notice).toMatchObject({kind: 'error'});
    expect(store.getState().notice!.id).toBeGreaterThan(firstId);
    store.getState().dismissNotice();
    expect(store.getState().notice).toBeNull();
  });
  it('a new call clears lastCall', () => {
    const {store} = setup();
    handlers.notice({kind: 'call-rejected', message: '', durationMs: 0});
    handlers.state(snap({role: 'client', phase: 'outgoing'}));
    expect(store.getState().lastCall).toBeNull();
  });
});

describe('call controls', () => {
  it('mirror native results', async () => {
    const {store} = setup();
    store.getState().toggleMic();
    store.getState().toggleCamera();
    store.getState().switchCamera();
    store.getState().toggleSpeaker();
    await tick();
    expect(store.getState()).toMatchObject({micEnabled: false, cameraEnabled: false, facing: 'back', speakerOn: false});
  });
});
