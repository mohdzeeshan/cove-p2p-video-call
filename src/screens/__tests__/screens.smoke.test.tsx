import React from 'react';
import {act, create} from 'react-test-renderer';
import {SafeAreaProvider} from 'react-native-safe-area-context';
import {useCallStore} from '../../core/callStore';
import {initialUiState, type CallUiState} from '../../core/types';
import {CallScreen} from '../CallScreen';
import {DiscoveryScreen} from '../DiscoveryScreen';
import {HomeScreen} from '../HomeScreen';
import {HostLobbyScreen} from '../HostLobbyScreen';
import {IncomingScreen} from '../IncomingScreen';
import {OutgoingScreen} from '../OutgoingScreen';
import {RoomScreen} from '../RoomScreen';
import {PipView} from '../../components/PipView';
import {NoticeToast} from '../../components/NoticeToast';

jest.mock('../../core/native', () => {
  const noSub = () => ({remove: () => {}});
  return {
    nativeAvailable: false,
    CoveCall: {
      onStateChanged: noSub,
      onNotice: noSub,
      onHostFound: noSub,
      onHostLost: noSub,
      getState: () => Promise.resolve(null),
    },
  };
});

const metrics = {frame: {x: 0, y: 0, width: 360, height: 800}, insets: {top: 24, left: 0, right: 0, bottom: 16}};

const cases: Array<[string, React.ComponentType, Partial<CallUiState>]> = [
  ['Home', HomeScreen, {}],
  ['HostLobby', HostLobbyScreen, {mode: 'host', phase: 'hosting', roomId: 'K7M2QX', localAddress: '1.2.3.4', port: 47800}],
  ['HostLobby no net', HostLobbyScreen, {mode: 'host', phase: 'hosting', networkAvailable: false}],
  ['Discovery empty', DiscoveryScreen, {mode: 'client', discovering: true}],
  [
    'Discovery hosts',
    DiscoveryScreen,
    {mode: 'client', discovering: true, hosts: [{serviceName: 'A', address: '1.1.1.1', port: 1, roomId: ''}]},
  ],
  ['Connecting', DiscoveryScreen, {mode: 'client', phase: 'connecting', serviceName: 'Maya'}],
  ['Room client', RoomScreen, {mode: 'client', phase: 'joined', peerName: 'Maya'}],
  [
    'Room host lastCall',
    RoomScreen,
    {mode: 'host', phase: 'joined', lastCall: {kind: 'call-ended-local', peerName: 'Maya', durationMs: 134000}},
  ],
  ['Room reconnecting', RoomScreen, {mode: 'client', phase: 'reconnecting'}],
  ['Outgoing', OutgoingScreen, {mode: 'client', phase: 'outgoing', peerName: 'Maya'}],
  ['Incoming', IncomingScreen, {mode: 'host', phase: 'incoming', peerName: 'Maya'}],
  ['Call', CallScreen, {mode: 'client', phase: 'inCall', callActive: true, callStartedAtMs: Date.now() - 5000, remoteMicEnabled: false, audioInterrupted: true}],
  ['Call camera off', CallScreen, {mode: 'client', phase: 'reconnecting', callActive: true, remoteCameraEnabled: false, networkAvailable: false}],
  [
    'Call, 3 audio routes',
    CallScreen,
    {mode: 'client', phase: 'inCall', callActive: true, audioRoute: 'bluetooth', availableAudioRoutes: ['speaker', 'earpiece', 'bluetooth']},
  ],
  ['Call, wired route', CallScreen, {mode: 'client', phase: 'inCall', audioRoute: 'wired', availableAudioRoutes: ['speaker', 'wired']}],
  ['PiP view', PipView, {mode: 'client', phase: 'inCall', pictureInPicture: true, peerName: 'Maya'}],
  ['Toast', NoticeToast, {notice: {id: 1, kind: 'error', message: 'Oops', durationMs: 0}}],
];

describe('screens render without native video or module', () => {
  it.each(cases)('%s', async (_name, Screen, patch) => {
    useCallStore.setState({...initialUiState, ...patch});
    let tree: ReturnType<typeof create>;
    await act(async () => {
      tree = create(
        <SafeAreaProvider initialMetrics={metrics}>
          <Screen />
        </SafeAreaProvider>,
      );
    });
    expect(tree!.toJSON()).not.toBeNull();
    await act(async () => {
      tree.unmount();
    });
  });
});
