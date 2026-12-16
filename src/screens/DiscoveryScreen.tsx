import React, {useEffect, useRef, useState} from 'react';
import {Animated, FlatList, Pressable, StyleSheet, Text, View} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {useShallow} from 'zustand/react/shallow';
import {Chevron} from '../components/ActionCard';
import {Avatar} from '../components/Avatar';
import {Button} from '../components/Button';
import {cardStyle} from '../components/Card';
import {FadeSlideIn} from '../components/FadeSlideIn';
import {LastCallCard} from '../components/LastCallCard';
import {Logo} from '../components/Logo';
import {ManualConnectSheet} from '../components/ManualConnectSheet';
import {Ripple} from '../components/Ripple';
import {useCallStore} from '../core/callStore';
import {useUiStore} from '../core/uiStore';
import type {DiscoveredHost} from '../core/types';
import {alpha, colors, radii, spacing, type as typeScale} from '../theme';

function LiveDot() {
  const v = useRef(new Animated.Value(0.35)).current;
  useEffect(() => {
    const anim = Animated.loop(
      Animated.sequence([
        Animated.timing(v, {toValue: 1, duration: 800, useNativeDriver: true}),
        Animated.timing(v, {toValue: 0.35, duration: 800, useNativeDriver: true}),
      ]),
    );
    anim.start();
    return () => anim.stop();
  }, [v]);
  return <Animated.View style={[styles.liveDot, {opacity: v}]} />;
}

function SearchingRow() {
  return (
    <View style={styles.searching} accessibilityLiveRegion="polite">
      <LiveDot />
      <Text style={styles.searchingText}>Searching…</Text>
    </View>
  );
}

function EmptyState() {
  return (
    <View style={styles.empty}>
      <Ripple size={240} core={72} color={colors.amber}>
        <View style={styles.radarCore}>
          <Logo size={44} />
        </View>
      </Ripple>
      <Text style={styles.emptyTitle}>Looking for hosts on this Wi-Fi</Text>
      <Text style={styles.hint}>
        Make sure both phones are on the same Wi-Fi network and the other phone is hosting. Or enter its address
        manually.
      </Text>
    </View>
  );
}

function ConnectingState({label, onCancel}: {label: string; onCancel: () => void}) {
  return (
    <View style={styles.connecting}>
      <Ripple size={260} core={96} color={colors.amber}>
        <Avatar name={label} size={96} />
      </Ripple>
      <Text style={styles.emptyTitle} accessibilityLiveRegion="polite">
        Connecting to {label}…
      </Text>
      <Button label="Cancel" variant="secondary" onPress={onCancel} style={styles.cancel} />
    </View>
  );
}

export function DiscoveryScreen() {
  const insets = useSafeAreaInsets();
  const {hosts, phase, discovering, serviceName, busy} = useCallStore(
    useShallow(s => ({
      hosts: s.hosts,
      phase: s.phase,
      discovering: s.discovering,
      serviceName: s.serviceName,
      busy: s.busy,
    })),
  );
  const join = useCallStore(s => s.join);
  const leaveRoom = useCallStore(s => s.leaveRoom);
  const stopBrowsing = useCallStore(s => s.stopBrowsing);
  const displayName = useUiStore(s => s.displayName);
  const {manualOpen, manualPrefill, openManual, closeManual} = useUiStore(
    useShallow(s => ({
      manualOpen: s.manualOpen,
      manualPrefill: s.manualPrefill,
      openManual: s.openManual,
      closeManual: s.closeManual,
    })),
  );
  const [target, setTarget] = useState('');
  const connecting = phase === 'connecting';

  const connect = (t: {address: string; port: number; roomId: string}, label: string) => {
    setTarget(label);
    closeManual();
    join({...t, displayName});
  };

  const onRow = (h: DiscoveredHost) => {
    if (h.roomId === '') {
      openManual({address: h.address, port: String(h.port)});
    } else {
      connect({address: h.address, port: h.port, roomId: h.roomId}, h.serviceName);
    }
  };

  return (
    <View
      style={[
        styles.root,
        {
          paddingTop: insets.top + spacing.sm,
          paddingBottom: insets.bottom + spacing.lg,
          paddingLeft: insets.left + spacing.lg,
          paddingRight: insets.right + spacing.lg,
        },
      ]}>
      <View style={styles.header}>
        <Pressable
          accessibilityRole="button"
          accessibilityLabel="Back"
          hitSlop={8}
          onPress={() => (connecting ? leaveRoom() : stopBrowsing())}
          style={({pressed}) => [styles.back, pressed && styles.backPressed]}>
          <View style={styles.backChevron}>
            <Chevron color={colors.sand} size={11} />
          </View>
        </Pressable>
        <Text style={styles.title} accessibilityRole="header">
          Nearby
        </Text>
      </View>

      {connecting ? (
        <ConnectingState label={target || serviceName || 'host'} onCancel={() => leaveRoom()} />
      ) : (
        <>
          {discovering ? <SearchingRow /> : null}
          <LastCallCard />
          <FlatList
            style={styles.list}
            contentContainerStyle={hosts.length === 0 ? styles.emptyWrap : styles.listContent}
            data={hosts}
            keyExtractor={h => h.serviceName}
            ListEmptyComponent={<EmptyState />}
            ListFooterComponent={
              hosts.length > 0 ? (
                <Text style={styles.footerHint}>
                  Not seeing a phone? Check that it is hosting and on the same Wi-Fi.
                </Text>
              ) : undefined
            }
            renderItem={({item, index}) => (
              <FadeSlideIn delay={Math.min(index, 4) * 50}>
                <Pressable
                  accessibilityRole="button"
                  accessibilityLabel={`Join ${item.serviceName} at ${item.address}`}
                  disabled={busy}
                  onPress={() => onRow(item)}
                  style={({pressed}) => [styles.row, pressed && styles.rowPressed]}>
                  <Avatar name={item.serviceName} size={48} />
                  <View style={styles.rowTexts}>
                    <Text style={styles.rowName} numberOfLines={1}>
                      {item.serviceName}
                    </Text>
                    <Text style={styles.rowSub} numberOfLines={1}>
                      {item.address}:{item.port}
                    </Text>
                  </View>
                  <Chevron color={colors.muted} />
                </Pressable>
              </FadeSlideIn>
            )}
          />
          <Button label="Enter address manually" variant="secondary" onPress={() => openManual()} />
        </>
      )}

      <ManualConnectSheet
        visible={manualOpen && !connecting}
        initial={manualPrefill}
        onClose={closeManual}
        onConnect={t => connect(t, t.address)}
      />
    </View>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1, backgroundColor: colors.ink, gap: spacing.md},
  header: {flexDirection: 'row', alignItems: 'center', gap: spacing.md, minHeight: 48},
  back: {
    width: 44,
    height: 44,
    borderRadius: 22,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: alpha(colors.sand, 0.08),
  },
  backPressed: {backgroundColor: alpha(colors.sand, 0.16)},
  backChevron: {transform: [{rotate: '180deg'}]},
  title: {...typeScale.display, fontSize: 28, lineHeight: 34, color: colors.sand},
  searching: {
    flexDirection: 'row',
    alignItems: 'center',
    alignSelf: 'flex-start',
    gap: spacing.sm,
    backgroundColor: colors.surface,
    borderRadius: radii.pill,
    paddingVertical: spacing.sm,
    paddingHorizontal: spacing.md,
  },
  liveDot: {width: 8, height: 8, borderRadius: 4, backgroundColor: colors.mint},
  searchingText: {...typeScale.caption, color: colors.muted},
  list: {flex: 1},
  listContent: {gap: spacing.md, paddingVertical: spacing.sm},
  emptyWrap: {flexGrow: 1, justifyContent: 'center'},
  empty: {alignItems: 'center', gap: spacing.md, paddingHorizontal: spacing.lg},
  connecting: {flex: 1, alignItems: 'center', justifyContent: 'center', gap: spacing.md},
  cancel: {alignSelf: 'stretch', marginTop: spacing.lg, marginHorizontal: spacing.xl},
  radarCore: {
    width: 72,
    height: 72,
    borderRadius: 36,
    backgroundColor: colors.deepTeal,
    alignItems: 'center',
    justifyContent: 'center',
  },
  emptyTitle: {...typeScale.title, color: colors.sand, textAlign: 'center', marginTop: spacing.lg},
  hint: {...typeScale.body, color: colors.muted, textAlign: 'center', fontSize: 15},
  row: {
    ...cardStyle,
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.lg,
    minHeight: 80,
    paddingVertical: spacing.md,
  },
  footerHint: {...typeScale.caption, color: colors.muted, textAlign: 'center', marginTop: spacing.lg},
  rowPressed: {backgroundColor: colors.raised},
  rowTexts: {flex: 1, gap: 2},
  rowName: {...typeScale.title, fontSize: 18, lineHeight: 24, color: colors.sand},
  rowSub: {...typeScale.caption, color: colors.muted, fontVariant: ['tabular-nums']},
});
