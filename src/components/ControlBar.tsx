import React, { useState } from 'react';
import { Pressable, StyleSheet, Text, View } from 'react-native';
import { useShallow } from 'zustand/react/shallow';
import { useCallStore } from '../core/callStore';
import type { AudioRoute } from '../core/types';
import { alpha, colors, shadow, spacing } from '../theme';
import { AudioRouteSheet } from './AudioRouteSheet';
import { ROUTE_GLYPH, ROUTE_LABEL } from './audioRoutes';

export const CONTROL_BAR_HEIGHT = 112;

export type GlyphKind =
  | 'mic'
  | 'camera'
  | 'flip'
  | 'speaker'
  | 'speakerOff'
  | 'earpiece'
  | 'headset'
  | 'bluetooth'
  | 'minimise'
  | 'end';

/** Simple glyphs drawn from Views (no icon library available). */
export function Glyph({ kind, c }: { kind: GlyphKind; c: string }) {
  const fill = { backgroundColor: c };
  const line = { borderColor: c };
  switch (kind) {
    case 'mic':
      return (
        <View style={g.box}>
          <View style={[g.micCapsule, fill]} />
          <View style={[g.micCradle, line]} />
          <View style={[g.micStem, fill]} />
        </View>
      );
    case 'camera':
      return (
        <View style={[g.box, g.row]}>
          <View style={[g.camBody, fill]} />
          <View style={[g.camLens, { borderRightColor: c }]} />
        </View>
      );
    case 'flip':
      return (
        <View style={g.box}>
          <View style={[g.flipRing, line]} />
          <View style={[g.flipHead, { borderBottomColor: c }]} />
        </View>
      );
    case 'speaker':
    case 'speakerOff':
      return (
        <View style={[g.box, g.row]}>
          <View style={[g.spkBox, fill]} />
          <View style={[g.spkCone, { borderRightColor: c }]} />
          {kind === 'speaker' ? <View style={[g.spkWave, line]} /> : null}
        </View>
      );
    case 'earpiece':
      return (
        <View style={g.box}>
          <View style={[g.phoneBody, line]}>
            <View style={[g.phoneSlot, fill]} />
          </View>
        </View>
      );
    case 'headset':
      return (
        <View style={g.box}>
          <View style={[g.hsBand, line]} />
          <View style={[g.hsCup, g.hsLeft, fill]} />
          <View style={[g.hsCup, g.hsRight, fill]} />
        </View>
      );
    case 'bluetooth':
      return (
        <View style={g.box}>
          <View style={[g.btStem, fill]} />
          <View style={[g.btHead, g.btTop, line]} />
          <View style={[g.btHead, g.btBottom, line]} />
        </View>
      );
    case 'minimise':
      return (
        <View style={g.box}>
          <View style={[g.minFrame, line]} />
          <View style={[g.minInset, fill]} />
        </View>
      );
    case 'end':
      return (
        <View style={[g.box, g.endRot]}>
          <View style={[g.endBar, fill]} />
          <View style={[g.endTip, g.endLeft, fill]} />
          <View style={[g.endTip, g.endRight, fill]} />
        </View>
      );
  }
}

const g = StyleSheet.create({
  box: {
    width: 24,
    height: 24,
    alignItems: 'center',
    justifyContent: 'center',
  },
  row: { flexDirection: 'row' },
  micCapsule: { width: 8, height: 13, borderRadius: 4 },
  micCradle: {
    width: 16,
    height: 9,
    marginTop: -5,
    borderBottomLeftRadius: 8,
    borderBottomRightRadius: 8,
    borderWidth: 2,
    borderTopWidth: 0,
  },
  micStem: { width: 2, height: 3 },
  camBody: { width: 14, height: 12, borderRadius: 3 },
  camLens: {
    width: 0,
    height: 0,
    marginLeft: 1,
    borderTopWidth: 5,
    borderBottomWidth: 5,
    borderRightWidth: 6,
    borderTopColor: 'transparent',
    borderBottomColor: 'transparent',
  },
  flipRing: {
    width: 18,
    height: 18,
    borderRadius: 9,
    borderWidth: 2,
    borderTopColor: 'transparent',
    transform: [{ rotate: '20deg' }],
  },
  flipHead: {
    position: 'absolute',
    top: 2,
    right: 1,
    width: 0,
    height: 0,
    borderLeftWidth: 4,
    borderRightWidth: 4,
    borderBottomWidth: 6,
    borderLeftColor: 'transparent',
    borderRightColor: 'transparent',
    transform: [{ rotate: '60deg' }],
  },
  spkBox: {
    width: 5,
    height: 8,
    borderTopLeftRadius: 1,
    borderBottomLeftRadius: 1,
  },
  spkCone: {
    width: 0,
    height: 0,
    borderTopWidth: 7,
    borderBottomWidth: 7,
    borderRightWidth: 8,
    borderTopColor: 'transparent',
    borderBottomColor: 'transparent',
  },
  spkWave: {
    width: 8,
    height: 14,
    marginLeft: 1,
    borderRightWidth: 2.5,
    borderTopRightRadius: 8,
    borderBottomRightRadius: 8,
  },
  phoneBody: {
    width: 12,
    height: 20,
    borderRadius: 3.5,
    borderWidth: 2,
    alignItems: 'center',
  },
  phoneSlot: { width: 4, height: 2, borderRadius: 1, marginTop: 1.5 },
  hsBand: {
    position: 'absolute',
    top: 2,
    width: 18,
    height: 18,
    borderRadius: 9,
    borderWidth: 2,
    borderBottomColor: 'transparent',
  },
  hsCup: { position: 'absolute', bottom: 3, width: 6, height: 9, borderRadius: 3 },
  hsLeft: { left: 1 },
  hsRight: { right: 1 },
  btStem: { width: 2, height: 20, borderRadius: 1 },
  btHead: { position: 'absolute', width: 9, height: 9, left: 7.5 },
  btTop: { top: 3.9, borderTopWidth: 2, borderRightWidth: 2, transform: [{ rotate: '45deg' }] },
  btBottom: { top: 11.1, borderBottomWidth: 2, borderRightWidth: 2, transform: [{ rotate: '-45deg' }] },
  minFrame: { width: 20, height: 15, borderRadius: 3, borderWidth: 2 },
  minInset: { position: 'absolute', right: 2, bottom: 4, width: 9, height: 6, borderRadius: 1.5 },
  endRot: { transform: [{ rotate: '135deg' }] },
  endBar: { width: 22, height: 9, borderRadius: 4 },
  endTip: {
    position: 'absolute',
    top: 3,
    width: 7,
    height: 8,
    borderRadius: 2,
  },
  endLeft: { left: 1 },
  endRight: { right: 1 },
});

type CtrlProps = {
  label: string;
  a11y: string;
  glyph: GlyphKind;
  active?: boolean;
  danger?: boolean;
  /** Draws a diagonal slash through the glyph. */
  slash?: boolean;
  onPress: () => void;
};

function Ctrl({
  label,
  a11y,
  glyph,
  active = true,
  danger = false,
  slash = false,
  onPress,
}: CtrlProps) {
  const fg = danger ? colors.sand : active ? colors.sand : colors.ink;
  const size = danger ? 64 : 56;
  return (
    <View style={styles.col}>
      <View style={styles.slot}>
        <Pressable
          accessibilityRole="button"
          accessibilityLabel={a11y}
          accessibilityState={{ selected: active }}
          onPress={onPress}
          style={({ pressed }) => [
            styles.btn,
            { width: size, height: size, borderRadius: size / 2 },
            danger ? styles.danger : active ? styles.on : styles.off,
            pressed && styles.pressed,
          ]}
        >
          <Glyph kind={glyph} c={fg} />
          {slash ? (
            <View style={[styles.slash, { backgroundColor: fg }]} />
          ) : null}
        </Pressable>
      </View>
      <Text
        style={[styles.label, danger && styles.labelDanger]}
        numberOfLines={1}
      >
        {label}
      </Text>
    </View>
  );
}

export function ControlBar() {
  const { micEnabled, cameraEnabled, audioRoute, routes } = useCallStore(
    useShallow(s => ({
      micEnabled: s.micEnabled,
      cameraEnabled: s.cameraEnabled,
      audioRoute: s.audioRoute,
      routes: s.availableAudioRoutes,
    })),
  );
  const [sheetOpen, setSheetOpen] = useState(false);
  const toggleMic = useCallStore(s => s.toggleMic);
  const toggleCamera = useCallStore(s => s.toggleCamera);
  const switchCamera = useCallStore(s => s.switchCamera);
  const setAudioRoute = useCallStore(s => s.setAudioRoute);
  const endCall = useCallStore(s => s.endCall);

  const multi = routes.length >= 3;
  // Two routes: the button swaps to the other one. One or none: nothing to switch to.
  const other: AudioRoute | undefined = routes.find(r => r !== audioRoute);
  const onAudio = () => {
    if (multi) {
      setSheetOpen(true);
    } else if (other) {
      setAudioRoute(other);
    }
  };
  const current = ROUTE_LABEL[audioRoute];
  const audioHint = multi
    ? 'Opens the audio output list'
    : other
    ? `Switches to ${ROUTE_LABEL[other]}`
    : '';

  return (
    <View style={styles.pill}>
      <Ctrl
        label={micEnabled ? 'Mute' : 'Unmute'}
        a11y={micEnabled ? 'Mute microphone' : 'Unmute microphone'}
        active={micEnabled}
        slash={!micEnabled}
        glyph="mic"
        onPress={toggleMic}
      />
      <Ctrl
        label={cameraEnabled ? 'Camera' : 'Cam off'}
        a11y={cameraEnabled ? 'Turn camera off' : 'Turn camera on'}
        active={cameraEnabled}
        slash={!cameraEnabled}
        glyph="camera"
        onPress={toggleCamera}
      />
      <Ctrl
        label="Flip"
        a11y="Switch camera"
        glyph="flip"
        onPress={switchCamera}
      />
      <Ctrl
        label={current}
        a11y={`Audio output: ${current}. ${audioHint}`.trim()}
        active={audioRoute !== 'earpiece'}
        glyph={ROUTE_GLYPH[audioRoute]}
        onPress={onAudio}
      />
      <Ctrl
        label="End"
        a11y="End call"
        danger
        glyph="end"
        onPress={() => endCall()}
      />
      <AudioRouteSheet
        visible={sheetOpen}
        routes={routes}
        current={audioRoute}
        onSelect={r => {
          setSheetOpen(false);
          setAudioRoute(r);
        }}
        onClose={() => setSheetOpen(false)}
      />
    </View>
  );
}

const styles = StyleSheet.create({
  pill: {
    flexDirection: 'row',
    alignItems: 'flex-start',
    justifyContent: 'space-between',
    alignSelf: 'center',
    width: '100%',
    maxWidth: 400,
    paddingHorizontal: spacing.md,
    paddingTop: spacing.md,
    paddingBottom: spacing.sm,
    borderRadius: 36,
    backgroundColor: alpha(colors.ink, 0.72),
    borderWidth: 1,
    borderColor: alpha(colors.sand, 0.12),
    ...shadow.soft,
  },
  col: { alignItems: 'center', width: 64, gap: spacing.xs },
  slot: { height: 64, alignItems: 'center', justifyContent: 'center' },
  btn: { alignItems: 'center', justifyContent: 'center' },
  on: { backgroundColor: alpha(colors.sand, 0.16) },
  off: { backgroundColor: colors.sand },
  danger: { backgroundColor: colors.coral },
  pressed: { opacity: 0.75, transform: [{ scale: 0.96 }] },
  slash: {
    position: 'absolute',
    width: 2.5,
    height: 30,
    borderRadius: 2,
    transform: [{ rotate: '45deg' }],
  },
  labelDanger: { color: colors.coral },
  label: {
    color: alpha(colors.sand, 0.85),
    fontSize: 11,
    lineHeight: 14,
    fontWeight: '600',
  },
});
