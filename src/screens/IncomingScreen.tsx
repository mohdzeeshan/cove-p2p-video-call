import React, {useEffect} from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {useShallow} from 'zustand/react/shallow';
import {Avatar} from '../components/Avatar';
import {Glyph, type GlyphKind} from '../components/ControlBar';
import {Glow} from '../components/Glow';
import {PermissionCard} from '../components/PermissionCard';
import {Ripple} from '../components/Ripple';
import {onPermissionDenied, useCallStore} from '../core/callStore';
import {usePermissionGate} from '../permissions/usePermissionGate';
import {alpha, colors, fillAbsolute, shadow, spacing, type as typeScale} from '../theme';

function RoundButton({
  label,
  a11y,
  glyph,
  bg,
  fg,
  onPress,
  disabled,
}: {
  label: string;
  a11y: string;
  glyph: GlyphKind;
  bg: string;
  fg: string;
  onPress: () => void;
  disabled?: boolean;
}) {
  return (
    <View style={styles.btnCol}>
      <Pressable
        accessibilityRole="button"
        accessibilityLabel={a11y}
        accessibilityState={{disabled: !!disabled}}
        disabled={disabled}
        onPress={onPress}
        style={({pressed}) => [styles.round, {backgroundColor: bg}, pressed && styles.pressed, disabled && styles.dim]}>
        <View style={styles.glyphScale}>
          <Glyph kind={glyph} c={fg} />
        </View>
      </Pressable>
      <Text style={styles.btnLabel}>{label}</Text>
    </View>
  );
}

/** Host: a call request is ringing. */
export function IncomingScreen() {
  const insets = useSafeAreaInsets();
  const {peerName, busy} = useCallStore(useShallow(s => ({peerName: s.peerName, busy: s.busy})));
  const acceptCall = useCallStore(s => s.acceptCall);
  const rejectCall = useCallStore(s => s.rejectCall);
  const gate = usePermissionGate(() => acceptCall(), {notifications: false});
  const {show} = gate;
  useEffect(() => onPermissionDenied(() => show('accept')), [show]);
  const peer = peerName || 'Someone';

  return (
    <View style={styles.root}>
      <View pointerEvents="none" style={styles.glow}>
        <Glow size={720} color={colors.teal} strength={0.04} />
      </View>
      <View style={[styles.center, {paddingTop: insets.top}]}>
        <Ripple size={320} core={128} color={colors.mint}>
          <Avatar name={peer} size={128} />
        </Ripple>
        <View style={styles.texts} accessible accessibilityLiveRegion="polite" accessibilityLabel={`${peer} is calling`}>
          <Text style={styles.name} numberOfLines={2} adjustsFontSizeToFit minimumFontScale={0.7}>
            {peer}
          </Text>
          <Text style={styles.calling}>is calling</Text>
          <Text style={styles.sub}>Cove video call</Text>
        </View>
      </View>

      {gate.block ? (
        <View style={[styles.permission, {paddingLeft: insets.left + spacing.lg, paddingRight: insets.right + spacing.lg}]}>
          <PermissionCard
            block={gate.block}
            onRetry={gate.retry}
            onSettings={gate.openSettings}
            onDismiss={gate.dismiss}
          />
        </View>
      ) : null}

      <View style={[styles.buttons, {paddingBottom: insets.bottom + spacing.xxl}]}>
        <RoundButton
          label="Decline"
          a11y="Decline call"
          glyph="end"
          bg={colors.coral}
          fg={colors.sand}
          disabled={busy}
          onPress={() => rejectCall()}
        />
        <RoundButton
          label="Accept"
          a11y="Accept video call"
          glyph="camera"
          bg={colors.mint}
          fg={colors.ink}
          disabled={busy}
          onPress={() => gate.run('accept')}
        />
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1, backgroundColor: colors.ink},
  glow: {...fillAbsolute, alignItems: 'center', justifyContent: 'center'},
  center: {...fillAbsolute, alignItems: 'center', justifyContent: 'center', gap: spacing.sm, paddingBottom: 140},
  texts: {alignItems: 'center', gap: spacing.xs, alignSelf: 'stretch', paddingHorizontal: spacing.xl, marginTop: spacing.md},
  name: {...typeScale.display, fontSize: 32, lineHeight: 38, color: colors.sand, textAlign: 'center'},
  calling: {...typeScale.body, fontSize: 18, color: colors.mint},
  glyphScale: {transform: [{scale: 1.35}]},
  sub: {...typeScale.caption, color: colors.muted, marginTop: spacing.xs},
  permission: {position: 'absolute', left: 0, right: 0, bottom: 200},
  buttons: {
    position: 'absolute',
    left: 0,
    right: 0,
    bottom: 0,
    flexDirection: 'row',
    justifyContent: 'center',
    gap: 96,
  },
  btnCol: {alignItems: 'center', gap: spacing.sm},
  round: {
    width: 80,
    height: 80,
    borderRadius: 40,
    alignItems: 'center',
    justifyContent: 'center',
    ...shadow.soft,
  },
  pressed: {opacity: 0.8, transform: [{scale: 0.95}]},
  dim: {opacity: 0.5},
  btnLabel: {...typeScale.label, color: alpha(colors.sand, 0.9)},
});
