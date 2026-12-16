import React, {useSyncExternalStore} from 'react';
import {Modal, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {useCallStore} from '../core/callStore';
import {useUiStore} from '../core/uiStore';
import {initialUiState, type CallUiState, type DiscoveredHost, type NoticeKind} from '../core/types';
import {alpha, colors, radii, spacing, type as typeScale} from '../theme';

/**
 * Dev-only. Mock call states for visual review. has*Video stay false so the
 * native video views never mount in preview.
 */

let mocking = false;
const listeners = new Set<() => void>();
function setMocking(v: boolean) {
  mocking = v;
  listeners.forEach(l => l());
}
function subscribe(l: () => void) {
  listeners.add(l);
  return () => {
    listeners.delete(l);
  };
}

const HOSTS: DiscoveredHost[] = [
  {serviceName: 'Maya’s Pixel', address: '192.168.1.21', port: 47800, roomId: 'K7M2QX'},
  {serviceName: 'Galaxy S24', address: '192.168.1.34', port: 47801, roomId: 'RT4PW9'},
  {serviceName: 'Tom', address: '192.168.1.57', port: 47800, roomId: ''},
];

function apply(patch: Partial<CallUiState>) {
  setMocking(true);
  useUiStore.getState().closeManual();
  useCallStore.setState({...initialUiState, ...patch});
}

const HOST_ROOM = {
  mode: 'host' as const,
  role: 'host' as const,
  roomId: 'K7M2QX',
  localAddress: '192.168.1.40',
  port: 47800,
  serviceName: 'Pixel 8',
};
const CLIENT_ROOM = {
  mode: 'client' as const,
  role: 'client' as const,
  roomId: 'K7M2QX',
  serviceName: 'Pixel 8',
  peerName: 'Maya',
  peerAddress: '192.168.1.21',
  localAddress: '192.168.1.40',
  port: 47800,
};
const callPatch = (phase: CallUiState['phase'], mode: 'host' | 'client' = 'client'): Partial<CallUiState> => ({
  ...(mode === 'host' ? HOST_ROOM : CLIENT_ROOM),
  peerName: 'Maya',
  peerAddress: '192.168.1.21',
  phase,
  callActive: true,
  callStartedAtMs: phase === 'negotiating' ? 0 : Date.now() - 754000,
});

function notice(kind: NoticeKind, message: string): Partial<CallUiState> {
  return {notice: {id: Date.now(), kind, message, durationMs: 0}};
}

function lastCall(kind: NoticeKind, durationMs: number, mode: 'host' | 'client' = 'client'): Partial<CallUiState> {
  return {
    ...(mode === 'host' ? HOST_ROOM : CLIENT_ROOM),
    phase: 'joined',
    peerName: 'Maya',
    peerAddress: '192.168.1.21',
    lastCall: {kind, peerName: 'Maya', durationMs},
  };
}

const LONG = 'sdk_gphone16k_arm64';
const LONGER = 'Alexandria’s Galaxy Z Fold Ultra Pro Max';

type Preset = {label: string; run: () => void};

const PRESETS: Preset[] = [
  {label: 'Host lobby', run: () => apply({...HOST_ROOM, phase: 'hosting'})},
  {label: 'Host lobby, no Wi-Fi', run: () => apply({...HOST_ROOM, phase: 'hosting', localAddress: '', networkAvailable: false})},
  {
    label: 'Host lobby + connection lost',
    run: () => apply({...HOST_ROOM, phase: 'hosting', lastCall: {kind: 'connection-lost', peerName: 'Maya', durationMs: 0}}),
  },
  {label: 'Discovery, 3 hosts', run: () => apply({mode: 'client', discovering: true, hosts: HOSTS})},
  {label: 'Discovery, empty', run: () => apply({mode: 'client', discovering: true})},
  {
    label: 'Discovery, manual sheet',
    run: () => {
      apply({mode: 'client', discovering: true, hosts: HOSTS});
      useUiStore.getState().openManual({address: '192.168.1.57', port: '47800'});
    },
  },
  {
    label: 'Discovery, manual sheet empty',
    run: () => {
      apply({mode: 'client', discovering: true});
      useUiStore.getState().openManual();
    },
  },
  {label: 'Connecting to host', run: () => apply({mode: 'client', phase: 'connecting', serviceName: 'Maya’s Pixel'})},
  {label: 'Room (client)', run: () => apply({...CLIENT_ROOM, phase: 'joined'})},
  {label: 'Room (host)', run: () => apply({...HOST_ROOM, phase: 'joined', peerName: 'Maya', peerAddress: '192.168.1.21'})},
  {label: 'Room, call ended 02:14', run: () => apply(lastCall('call-ended-local', 134000))},
  {label: 'Room, declined', run: () => apply(lastCall('call-rejected', 0))},
  {label: 'Room, no answer', run: () => apply(lastCall('call-unanswered', 0))},
  {label: 'Room, call failed', run: () => apply(lastCall('call-failed', 0))},
  {label: 'Room (host), cancelled', run: () => apply(lastCall('call-cancelled', 0, 'host'))},
  {label: 'Room, reconnecting (no call)', run: () => apply({...CLIENT_ROOM, phase: 'reconnecting'})},
  {label: 'Outgoing', run: () => apply({...CLIENT_ROOM, phase: 'outgoing'})},
  {label: 'Incoming', run: () => apply({...HOST_ROOM, phase: 'incoming', peerName: 'Maya'})},
  {label: 'Incoming, long name', run: () => apply({...HOST_ROOM, phase: 'incoming', peerName: LONG})},
  {label: 'Incoming, very long name', run: () => apply({...HOST_ROOM, phase: 'incoming', peerName: LONGER})},
  {label: 'Outgoing, long name', run: () => apply({...CLIENT_ROOM, phase: 'outgoing', peerName: LONG})},
  {label: 'Room, long name', run: () => apply({...CLIENT_ROOM, phase: 'joined', peerName: LONGER, serviceName: LONGER})},
  {label: 'In call, long name', run: () => apply({...callPatch('inCall'), peerName: LONGER, hasRemoteVideo: true})},
  {label: 'In call, long name, muted', run: () => apply({...callPatch('inCall'), peerName: LONGER, remoteMicEnabled: false, hasRemoteVideo: true})},
  {label: 'Negotiating', run: () => apply(callPatch('negotiating'))},
  {label: 'In call', run: () => apply(callPatch('inCall'))},
  {
    label: 'In call, audio: Phone (speaker/phone)',
    run: () =>
      apply({...callPatch('inCall'), speakerOn: false, audioRoute: 'earpiece', availableAudioRoutes: ['speaker', 'earpiece']}),
  },
  {
    label: 'In call, audio: Bluetooth (3 routes, tap for sheet)',
    run: () =>
      apply({
        ...callPatch('inCall'),
        speakerOn: false,
        audioRoute: 'bluetooth',
        availableAudioRoutes: ['speaker', 'earpiece', 'bluetooth'],
      }),
  },
  {
    label: 'In call, audio: Speaker / Headset',
    run: () =>
      apply({...callPatch('inCall'), speakerOn: false, audioRoute: 'wired', availableAudioRoutes: ['speaker', 'wired']}),
  },
  // The PiP layout hides every control including the exit chip, so these revert on their own.
  {
    label: 'PiP layout, no remote video (5 s)',
    run: () => {
      apply({...callPatch('inCall'), pictureInPicture: true});
      setTimeout(() => apply(callPatch('inCall')), 5000);
    },
  },
  {
    label: 'PiP layout, with remote video flag (native view, 5 s)',
    run: () => {
      apply({...callPatch('inCall'), pictureInPicture: true, hasRemoteVideo: true});
      setTimeout(() => apply(callPatch('inCall')), 5000);
    },
  },
  {label: 'In call, remote camera off', run: () => apply({...callPatch('inCall'), remoteCameraEnabled: false})},
  {label: 'In call, remote muted', run: () => apply({...callPatch('inCall'), remoteMicEnabled: false})},
  {label: 'In call, audio interrupted', run: () => apply({...callPatch('inCall'), audioInterrupted: true})},
  {
    label: 'In call, mic+cam off',
    run: () => apply({...callPatch('inCall'), micEnabled: false, cameraEnabled: false, speakerOn: false}),
  },
  {label: 'In call, no network', run: () => apply({...callPatch('inCall'), networkAvailable: false})},
  {label: 'Reconnecting (in call)', run: () => apply(callPatch('reconnecting'))},
  {label: 'Notice: peer joined', run: () => apply({...HOST_ROOM, phase: 'hosting', ...notice('peer-joined', 'Maya joined your room')})},
  {label: 'Notice: peer left', run: () => apply({...HOST_ROOM, phase: 'hosting', ...notice('peer-left', 'Maya left the room')})},
  {label: 'Notice: server stopped', run: () => apply({mode: 'client', ...notice('server-stopped', 'Maya stopped hosting')})},
  {label: 'Notice: reconnected', run: () => apply({...callPatch('inCall'), ...notice('reconnected', 'Back online')})},
  {label: 'Notice: audio resumed', run: () => apply({...callPatch('inCall'), ...notice('audio-resumed', 'Call audio resumed')})},
  {label: 'Notice: error', run: () => apply({...notice('error', 'Could not reach the host')})},
];

export function DesignPreview({visible, onClose}: {visible: boolean; onClose: () => void}) {
  const insets = useSafeAreaInsets();
  return (
    <Modal visible={visible} transparent animationType="slide" onRequestClose={onClose}>
      <View style={styles.backdrop}>
        <View style={[styles.sheet, {paddingBottom: insets.bottom + spacing.lg}]}>
          <Text style={styles.title}>Design preview</Text>
          <ScrollView contentContainerStyle={styles.list}>
            {PRESETS.map(p => (
              <Pressable
                key={p.label}
                accessibilityRole="button"
                style={({pressed}) => [styles.btn, pressed && styles.btnPressed]}
                onPress={() => {
                  onClose();
                  p.run();
                }}>
                <Text style={styles.btnText}>{p.label}</Text>
              </Pressable>
            ))}
          </ScrollView>
          <Pressable accessibilityRole="button" style={styles.close} onPress={onClose}>
            <Text style={styles.btnText}>Close</Text>
          </Pressable>
        </View>
      </View>
    </Modal>
  );
}

/** Floating escape hatch while a mock state is shown (buttons still call native; they fail harmlessly). */
export function DevPreviewExit() {
  const active = useSyncExternalStore(subscribe, () => mocking);
  const insets = useSafeAreaInsets();
  const pip = useCallStore(s => s.pictureInPicture);
  if (!active || pip) {
    return null;
  }
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel="Exit design preview"
      onPress={() => {
        setMocking(false);
        useUiStore.getState().closeManual();
        useCallStore.setState(initialUiState);
      }}
      style={[styles.exit, {top: insets.top + 2}]}>
      <Text style={styles.exitText}>exit preview</Text>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  backdrop: {flex: 1, justifyContent: 'flex-end', backgroundColor: alpha(colors.ink, 0.7)},
  sheet: {
    maxHeight: '85%',
    backgroundColor: colors.surface,
    borderTopLeftRadius: radii.card,
    borderTopRightRadius: radii.card,
    padding: spacing.lg,
    gap: spacing.md,
  },
  title: {...typeScale.title, color: colors.sand},
  list: {gap: spacing.sm},
  btn: {backgroundColor: colors.raised, borderRadius: radii.button, padding: spacing.lg},
  btnPressed: {backgroundColor: colors.deepTeal},
  btnText: {...typeScale.label, color: colors.sand},
  close: {borderRadius: radii.button, padding: spacing.lg, alignItems: 'center'},
  exit: {
    position: 'absolute',
    right: 8,
    zIndex: 100,
    backgroundColor: alpha(colors.coral, 0.9),
    borderRadius: radii.pill,
    paddingHorizontal: spacing.md,
    paddingVertical: 2,
  },
  exitText: {color: colors.sand, fontSize: 10, fontWeight: '700'},
});
