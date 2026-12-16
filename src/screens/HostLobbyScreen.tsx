import React from 'react';
import {ScrollView, StyleSheet, Text, View} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {useShallow} from 'zustand/react/shallow';
import {Button} from '../components/Button';
import {cardStyle} from '../components/Card';
import {FadeSlideIn} from '../components/FadeSlideIn';
import {Glow} from '../components/Glow';
import {InfoRow, MONO} from '../components/InfoRow';
import {LastCallCard} from '../components/LastCallCard';
import {Logo} from '../components/Logo';
import {Ripple} from '../components/Ripple';
import {useCallStore} from '../core/callStore';
import {alpha, colors, fillAbsolute, shadow, spacing, type as typeScale} from '../theme';

export function HostLobbyScreen() {
  const insets = useSafeAreaInsets();
  const {roomId, localAddress, port, serviceName, networkAvailable, busy} = useCallStore(
    useShallow(s => ({
      roomId: s.roomId,
      localAddress: s.localAddress,
      port: s.port,
      serviceName: s.serviceName,
      networkAvailable: s.networkAvailable,
      busy: s.busy,
    })),
  );
  const stopHosting = useCallStore(s => s.stopHosting);

  return (
    <View style={styles.root}>
      <View pointerEvents="none" style={styles.glow}>
        <Glow size={560} color={colors.teal} strength={0.03} />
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
        ]}>
        <View style={styles.header}>
          <Logo size={32} />
          <View style={styles.headerTexts}>
            <Text style={styles.title}>Hosting</Text>
            <Text style={styles.subtitle} numberOfLines={1}>
              as {serviceName || 'this phone'}
            </Text>
          </View>
        </View>

        <LastCallCard />

        <FadeSlideIn>
          <View style={styles.roomCard}>
            <Text style={styles.roomLabel}>ROOM ID</Text>
            <Text style={styles.roomId} selectable accessibilityLabel={`Room ID ${roomId.split('').join(' ')}`}>
              {roomId || '······'}
            </Text>
          </View>
        </FadeSlideIn>

        <FadeSlideIn delay={80}>
          <View style={styles.card}>
            <InfoRow label="IP address" value={localAddress || 'Not available'} mono />
            <InfoRow label="Port" value={port > 0 ? String(port) : '-'} mono last />
          </View>
          <Text style={styles.hint}>On the other phone: Join a call, or enter these manually</Text>
        </FadeSlideIn>

        <FadeSlideIn delay={160}>
          <View style={[styles.status, !networkAvailable && styles.statusBad]} accessibilityLiveRegion="polite">
            {networkAvailable ? (
              <Ripple size={56} core={20} color={colors.mint} rings={2}>
                <View style={styles.statusDot} />
              </Ripple>
            ) : (
              <View style={styles.noNetIcon}>
                <View style={styles.noNetDot} />
              </View>
            )}
            <View style={styles.statusTexts}>
              <Text style={styles.statusTitle}>
                {networkAvailable ? 'Server running' : 'No Wi-Fi network'}
              </Text>
              <Text style={styles.statusSub}>
                {networkAvailable
                  ? 'Waiting for someone to join'
                  : 'Connect to Wi-Fi or turn on a hotspot so the other phone can reach you'}
              </Text>
            </View>
          </View>
        </FadeSlideIn>

        <View style={styles.spacer} />
        <Button label="Stop hosting" variant="secondary" disabled={busy} onPress={() => stopHosting()} />
      </ScrollView>
    </View>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1, backgroundColor: colors.ink},
  glow: {...fillAbsolute, alignItems: 'center', top: -120},
  content: {flexGrow: 1, gap: spacing.lg, width: '100%', maxWidth: 520, alignSelf: 'center'},
  header: {flexDirection: 'row', alignItems: 'center', gap: spacing.md},
  headerTexts: {flex: 1},
  title: {...typeScale.title, color: colors.sand},
  subtitle: {...typeScale.caption, color: colors.muted},
  roomCard: {
    ...cardStyle,
    ...shadow.soft,
    alignItems: 'center',
    gap: spacing.sm,
    paddingVertical: spacing.xl,
    backgroundColor: colors.deepTeal,
    borderColor: alpha(colors.amber, 0.35),
    borderWidth: 1.5,
  },
  roomLabel: {...typeScale.label, fontSize: 13, letterSpacing: 2.5, color: colors.muted},
  roomId: {
    fontFamily: MONO,
    fontSize: 46,
    lineHeight: 56,
    fontWeight: '700',
    letterSpacing: 10,
    color: colors.amber,
    paddingLeft: 10,
  },
  card: {...cardStyle, paddingVertical: spacing.xs},
  hint: {...typeScale.caption, color: colors.muted, marginTop: spacing.md, textAlign: 'center'},
  status: {
    ...cardStyle,
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.md,
    borderColor: alpha(colors.mint, 0.3),
  },
  statusBad: {borderColor: alpha(colors.coral, 0.5)},
  statusDot: {width: 12, height: 12, borderRadius: 6, backgroundColor: colors.mint},
  noNetIcon: {
    width: 56,
    height: 56,
    alignItems: 'center',
    justifyContent: 'center',
  },
  noNetDot: {width: 14, height: 14, borderRadius: 7, backgroundColor: colors.coral},
  statusTexts: {flex: 1, gap: 2},
  statusTitle: {...typeScale.title, fontSize: 18, color: colors.sand},
  statusSub: {...typeScale.caption, fontSize: 14, lineHeight: 20, color: colors.muted},
  spacer: {flexGrow: 1, minHeight: spacing.md},
});
