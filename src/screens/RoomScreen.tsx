import React, {useEffect} from 'react';
import {ScrollView, StyleSheet, Text, View} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {useShallow} from 'zustand/react/shallow';
import {Avatar} from '../components/Avatar';
import {Button} from '../components/Button';
import {cardStyle} from '../components/Card';
import {FadeSlideIn} from '../components/FadeSlideIn';
import {Glow} from '../components/Glow';
import {InfoRow} from '../components/InfoRow';
import {LastCallCard} from '../components/LastCallCard';
import {PermissionCard} from '../components/PermissionCard';
import {onPermissionDenied, useCallStore} from '../core/callStore';
import {usePermissionGate} from '../permissions/usePermissionGate';
import {alpha, colors, fillAbsolute, radii, spacing, type as typeScale} from '../theme';

/** Connected to the peer, no call running (both roles). Also shown while reconnecting without a call. */
export function RoomScreen() {
  const insets = useSafeAreaInsets();
  const {mode, phase, peerName, peerAddress, roomId, serviceName, busy, networkAvailable} = useCallStore(
    useShallow(s => ({
      mode: s.mode,
      phase: s.phase,
      peerName: s.peerName,
      peerAddress: s.peerAddress,
      roomId: s.roomId,
      serviceName: s.serviceName,
      busy: s.busy,
      networkAvailable: s.networkAvailable,
    })),
  );
  const startCall = useCallStore(s => s.startCall);
  const leaveRoom = useCallStore(s => s.leaveRoom);
  const stopHosting = useCallStore(s => s.stopHosting);

  const gate = usePermissionGate(() => startCall(), {notifications: false});
  const {show} = gate;
  useEffect(() => onPermissionDenied(() => show('startCall')), [show]);

  const host = mode === 'host';
  const reconnecting = phase === 'reconnecting';
  const peer = peerName || (host ? 'Someone' : serviceName || 'the host');
  const statusColor = reconnecting ? colors.amber : colors.mint;
  const statusText = reconnecting
    ? 'Reconnecting…'
    : host
    ? `${peer} joined your room`
    : `Connected to ${peer}`;

  return (
    <View style={styles.root}>
      <View pointerEvents="none" style={styles.glow}>
        <Glow size={560} color={reconnecting ? colors.amber : colors.teal} strength={reconnecting ? 0.012 : 0.03} />
      </View>
      <ScrollView
        contentContainerStyle={[
          styles.content,
          {
            paddingTop: insets.top + spacing.lg,
            paddingBottom: insets.bottom + spacing.lg,
            paddingLeft: insets.left + spacing.lg,
            paddingRight: insets.right + spacing.lg,
          },
        ]}
        keyboardShouldPersistTaps="handled">
        <LastCallCard />

        <FadeSlideIn style={styles.hero}>
          <Avatar name={peer} size={96} />
          <Text style={styles.name} numberOfLines={2} adjustsFontSizeToFit minimumFontScale={0.7}>
            {peer}
          </Text>
          <View
            style={[styles.pill, {borderColor: alpha(statusColor, 0.45)}]}
            accessibilityLiveRegion="polite">
            <View style={[styles.dot, {backgroundColor: statusColor}]} />
            <Text style={styles.pillText} numberOfLines={1}>
              {statusText}
            </Text>
          </View>
          {!networkAvailable ? (
            <View style={[styles.pill, {borderColor: alpha(colors.coral, 0.5)}]}>
              <View style={[styles.dot, {backgroundColor: colors.coral}]} />
              <Text style={styles.pillText}>No Wi-Fi network</Text>
            </View>
          ) : null}
        </FadeSlideIn>

        <FadeSlideIn delay={80}>
          <View style={styles.card}>
            <InfoRow label="Room ID" value={roomId || '-'} mono />
            <InfoRow label="Peer address" value={peerAddress || '-'} mono last />
          </View>
        </FadeSlideIn>

        {gate.block ? (
          <PermissionCard
            block={gate.block}
            onRetry={gate.retry}
            onSettings={gate.openSettings}
            onDismiss={gate.dismiss}
          />
        ) : null}

        <View style={styles.spacer} />

        {host ? (
          <View style={styles.actions}>
            <Text style={styles.waiting}>
              {reconnecting ? 'Waiting for the connection to come back' : 'Waiting for them to call'}
            </Text>
            <Button label="Stop hosting" variant="secondary" disabled={busy} onPress={() => stopHosting()} />
          </View>
        ) : (
          <View style={styles.actions}>
            <Button
              label="Start video call"
              disabled={reconnecting || busy}
              onPress={() => gate.run('startCall')}
              style={styles.big}
            />
            <Button label="Leave room" variant="ghost" onPress={() => leaveRoom()} />
          </View>
        )}
      </ScrollView>
    </View>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1, backgroundColor: colors.ink},
  glow: {...fillAbsolute, alignItems: 'center', top: -100},
  content: {flexGrow: 1, gap: spacing.lg, width: '100%', maxWidth: 520, alignSelf: 'center'},
  hero: {alignItems: 'center', gap: spacing.md, paddingTop: spacing.xl},
  name: {...typeScale.display, fontSize: 30, lineHeight: 36, color: colors.sand, textAlign: 'center', maxWidth: '90%'},
  pill: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.sm,
    backgroundColor: colors.surface,
    borderWidth: 1,
    borderRadius: radii.pill,
    paddingVertical: spacing.sm,
    paddingHorizontal: spacing.lg,
    maxWidth: '100%',
  },
  dot: {width: 9, height: 9, borderRadius: 5},
  pillText: {...typeScale.label, color: colors.sand, flexShrink: 1},
  card: {...cardStyle, paddingVertical: spacing.xs},
  spacer: {flexGrow: 1, minHeight: spacing.lg},
  actions: {gap: spacing.sm},
  big: {minHeight: 64, borderRadius: radii.card},
  waiting: {...typeScale.body, color: colors.muted, textAlign: 'center', marginBottom: spacing.sm},
});
