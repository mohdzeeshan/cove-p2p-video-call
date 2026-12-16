import React from 'react';
import { Pressable, StyleSheet, Text, useWindowDimensions, View } from 'react-native';
import { useSafeAreaInsets } from 'react-native-safe-area-context';
import { useShallow } from 'zustand/react/shallow';
import { Avatar } from '../components/Avatar';
import { CONTROL_BAR_HEIGHT, ControlBar, Glyph } from '../components/ControlBar';
import { Glow } from '../components/Glow';
import { Ripple } from '../components/Ripple';
import { Scrim } from '../components/Scrim';
import { Banner } from '../components/Banner';
import { VideoView } from '../components/VideoView';
import { useCallStore } from '../core/callStore';
import { formatDuration } from '../core/format';
import { useCallSeconds } from '../core/useCallSeconds';
import {
  alpha,
  colors,
  fillAbsolute,
  radii,
  shadow,
  spacing,
  type as typeScale,
} from '../theme';

function RemoteLayer() {
  const { hasRemoteVideo, remoteCameraEnabled, peerName, phase, pip } = useCallStore(
    useShallow(s => ({
      pip: s.pictureInPicture,
      hasRemoteVideo: s.hasRemoteVideo,
      remoteCameraEnabled: s.remoteCameraEnabled,
      peerName: s.peerName,
      phase: s.phase,
    })),
  );
  const { height } = useWindowDimensions();
  const showVideo = hasRemoteVideo && remoteCameraEnabled;
  const compact = height < 520;
  const status =
    phase === 'negotiating'
      ? 'Connecting…'
      : phase === 'reconnecting'
      ? 'Reconnecting…'
      : !remoteCameraEnabled
      ? 'Camera off'
      : 'Waiting for video…';
  return (
    <View style={[StyleSheet.absoluteFill, styles.placeholder]}>
      <Glow size={720} color={colors.teal} strength={0.03} />
      <View
        style={[styles.placeholderCenter, compact && styles.placeholderCompact]}
      >
        <Ripple
          size={compact ? 176 : 320}
          core={compact ? 80 : 128}
          color={colors.teal}
        >
          <Avatar name={peerName} size={compact ? 80 : 128} />
        </Ripple>
        <View style={compact ? styles.compactTexts : styles.centerTexts}>
          <Text
            style={[styles.placeholderName, !compact && styles.placeholderNameCenter]}
            numberOfLines={2}
            adjustsFontSizeToFit
            minimumFontScale={0.7}
          >
            {peerName || 'Someone nearby'}
          </Text>
          <Text style={styles.placeholderStatus}>{status}</Text>
        </View>
      </View>
      <VideoView
        source="remote"
        active={showVideo && !pip}
        style={StyleSheet.absoluteFill}
      />
    </View>
  );
}

function LocalPip({ bottom }: { bottom: number }) {
  const { hasLocalVideo, cameraEnabled, facing } = useCallStore(
    useShallow(s => ({
      hasLocalVideo: s.hasLocalVideo,
      cameraEnabled: s.cameraEnabled,
      facing: s.facing,
    })),
  );
  const { width, height } = useWindowDimensions();
  const portrait = height >= width;
  const size = portrait
    ? { width: 112, height: 150 }
    : { width: 150, height: 112 };
  const insets = useSafeAreaInsets();
  return (
    <View
      style={[styles.pip, size, { bottom, right: insets.right + spacing.lg }]}
    >
      <View style={styles.pipOff}>
        <View style={styles.pipOffIcon} />
        <Text style={styles.pipOffText}>Camera off</Text>
      </View>
      <VideoView
        source="local"
        active={cameraEnabled && hasLocalVideo}
        overlay
        mirror={facing === 'front'}
        style={StyleSheet.absoluteFill}
      />
    </View>
  );
}

function Pill({
  dot,
  text,
  bg,
  fg = colors.sand,
}: {
  dot: string;
  text: string;
  bg: string;
  fg?: string;
}) {
  return (
    <View
      style={[styles.pill, { backgroundColor: bg }]}
      accessibilityLiveRegion="polite"
    >
      <View style={[styles.pillDot, { backgroundColor: dot }]} />
      <Text style={[styles.pillText, { color: fg }]}>{text}</Text>
    </View>
  );
}

function StatusPills() {
  const { phase, networkAvailable, callStartedAtMs } = useCallStore(
    useShallow(s => ({
      phase: s.phase,
      networkAvailable: s.networkAvailable,
      callStartedAtMs: s.callStartedAtMs,
    })),
  );
  const seconds = useCallSeconds(callStartedAtMs);
  const time = seconds === null ? null : formatDuration(seconds);
  const scrimBg = alpha(colors.ink, 0.62);
  return (
    <View style={styles.pills}>
      {phase === 'inCall' ? (
        <Pill dot={colors.mint} text={time ?? '00:00'} bg={scrimBg} />
      ) : null}
      {phase === 'negotiating' ? (
        <Pill dot={colors.amber} text="Connecting…" bg={scrimBg} />
      ) : null}
      {phase === 'reconnecting' ? (
        <Pill
          dot={colors.ink}
          text={time ? `Reconnecting… ${time}` : 'Reconnecting…'}
          bg={colors.amber}
          fg={colors.ink}
        />
      ) : null}
      {!networkAvailable ? (
        <Pill dot={colors.sand} text="No Wi-Fi network" bg={colors.coral} />
      ) : null}
    </View>
  );
}

function PeerName() {
  const { peerName, hasVideo, remoteMicEnabled } = useCallStore(
    useShallow(s => ({
      peerName: s.peerName,
      hasVideo: s.hasRemoteVideo && s.remoteCameraEnabled,
      remoteMicEnabled: s.remoteMicEnabled,
    })),
  );
  return (
    <View style={styles.peerRow}>
      {hasVideo ? (
        <Text style={styles.peer} numberOfLines={1}>
          {peerName || 'Connecting…'}
        </Text>
      ) : null}
      {!remoteMicEnabled ? (
        <View style={styles.muted} accessibilityLabel="Muted">
          <Text style={styles.mutedText}>Muted</Text>
        </View>
      ) : null}
    </View>
  );
}

function AudioBanner() {
  const audioInterrupted = useCallStore(s => s.audioInterrupted);
  if (!audioInterrupted) {
    return null;
  }
  return (
    <View style={styles.audioBanner}>
      <Banner text="Call audio paused by another app" tone="warning" />
    </View>
  );
}

function MinimiseButton() {
  const insets = useSafeAreaInsets();
  const enterPictureInPicture = useCallStore(s => s.enterPictureInPicture);
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel="Minimise to picture-in-picture window"
      hitSlop={8}
      onPress={enterPictureInPicture}
      style={({ pressed }) => [
        styles.minimise,
        { top: insets.top + spacing.lg - 2, right: insets.right + spacing.xl },
        pressed && styles.minimisePressed,
      ]}
    >
      <Glyph kind="minimise" c={colors.sand} />
    </Pressable>
  );
}

export function CallScreen() {
  const insets = useSafeAreaInsets();
  const barBottom = insets.bottom + spacing.lg;
  return (
    <View style={styles.root}>
      <RemoteLayer />
      <Scrim edge="top" height={insets.top + 190} strength={0.75} />
      <Scrim edge="bottom" height={260} strength={0.8} />
      <LocalPip bottom={barBottom + CONTROL_BAR_HEIGHT + spacing.lg} />
      <View
        pointerEvents="none"
        style={[
          styles.top,
          {
            paddingTop: insets.top + spacing.lg,
            paddingLeft: insets.left + spacing.xl,
            paddingRight: insets.right + spacing.xl + 56,
          },
        ]}
      >
        <PeerName />
        <StatusPills />
        <AudioBanner />
      </View>
      <MinimiseButton />
      <View
        style={[
          styles.bottom,
          {
            paddingBottom: barBottom,
            paddingLeft: insets.left + spacing.lg,
            paddingRight: insets.right + spacing.lg,
          },
        ]}
      >
        <ControlBar />
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1, backgroundColor: colors.ink },
  placeholder: {
    backgroundColor: colors.ink,
    alignItems: 'center',
    justifyContent: 'center',
  },
  placeholderCenter: {
    ...fillAbsolute,
    paddingBottom: 220,
    alignItems: 'center',
    justifyContent: 'center',
    gap: spacing.sm,
  },
  placeholderCompact: {
    flexDirection: 'row',
    paddingBottom: 130,
    gap: spacing.xl,
  },
  centerTexts: { alignItems: 'center', gap: spacing.sm, alignSelf: 'stretch' },
  compactTexts: { alignItems: 'flex-start', gap: spacing.xs },
  placeholderName: {
    ...typeScale.display,
    fontSize: 28,
    color: colors.sand,
    marginTop: spacing.sm,
    maxWidth: '80%',
  },
  placeholderNameCenter: { textAlign: 'center', alignSelf: 'stretch', maxWidth: '100%', marginHorizontal: spacing.xl },
  placeholderStatus: { ...typeScale.body, color: colors.muted },
  pip: {
    position: 'absolute',
    zIndex: 10,
    borderRadius: 20,
    overflow: 'hidden',
    backgroundColor: colors.raised,
    borderWidth: 1.5,
    borderColor: alpha(colors.sand, 0.55),
    ...shadow.soft,
  },
  pipOff: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    gap: spacing.sm,
  },
  pipOffIcon: {
    width: 24,
    height: 24,
    borderRadius: 12,
    borderWidth: 2,
    borderColor: colors.muted,
  },
  pipOffText: { ...typeScale.caption, color: colors.muted },
  top: {
    position: 'absolute',
    top: 0,
    left: 0,
    right: 0,
    gap: spacing.sm,
    alignItems: 'flex-start',
  },
  peer: {
    ...typeScale.title,
    fontSize: 24,
    color: colors.sand,
    flexShrink: 1,
    textShadowColor: 'rgba(0,0,0,0.6)',
    textShadowRadius: 6,
    textShadowOffset: { width: 0, height: 1 },
  },
  peerRow: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm, maxWidth: '100%' },
  muted: {
    borderRadius: radii.pill,
    paddingVertical: 3,
    paddingHorizontal: spacing.sm,
    backgroundColor: alpha(colors.coral, 0.9),
  },
  mutedText: { ...typeScale.caption, fontWeight: '700', color: colors.sand },
  audioBanner: { alignSelf: 'stretch', marginTop: spacing.xs },
  pills: { gap: spacing.sm, alignItems: 'flex-start' },
  pill: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.sm,
    borderRadius: radii.pill,
    paddingVertical: 6,
    paddingHorizontal: spacing.md,
    borderWidth: 1,
    borderColor: alpha(colors.sand, 0.12),
  },
  pillDot: { width: 8, height: 8, borderRadius: 4 },
  pillText: { ...typeScale.label, fontSize: 14, fontVariant: ['tabular-nums'] },
  minimise: {
    position: 'absolute',
    zIndex: 20,
    width: 44,
    height: 44,
    borderRadius: 22,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: alpha(colors.ink, 0.45),
    borderWidth: 1,
    borderColor: alpha(colors.sand, 0.12),
  },
  minimisePressed: { backgroundColor: alpha(colors.sand, 0.16) },
  bottom: { position: 'absolute', bottom: 0, left: 0, right: 0 },
});
