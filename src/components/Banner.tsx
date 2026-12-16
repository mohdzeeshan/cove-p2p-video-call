import React from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import {alpha, colors, radii, spacing, type as typeScale} from '../theme';

type Props = {
  text: string;
  tone?: 'info' | 'warning' | 'error';
  onDismiss?: () => void;
};

const toneColor = {info: colors.mint, warning: colors.amber, error: colors.coral} as const;

export function Banner({text, tone = 'info', onDismiss}: Props) {
  const c = toneColor[tone];
  return (
    <View
      style={[styles.box, {borderColor: alpha(c, 0.45), backgroundColor: colors.surface}]}
      accessibilityLiveRegion="polite">
      <View style={[styles.dot, {backgroundColor: c}]} />
      <Text style={styles.text}>{text}</Text>
      {onDismiss ? (
        <Pressable
          accessibilityRole="button"
          accessibilityLabel="Dismiss"
          hitSlop={12}
          onPress={onDismiss}>
          <Text style={[styles.dismiss, {color: c}]}>Dismiss</Text>
        </Pressable>
      ) : null}
    </View>
  );
}

const styles = StyleSheet.create({
  box: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.md,
    borderWidth: 1,
    borderRadius: radii.card,
    paddingVertical: spacing.md,
    paddingHorizontal: spacing.lg,
  },
  dot: {width: 8, height: 8, borderRadius: 4},
  text: {...typeScale.caption, flex: 1, color: colors.sand, fontSize: 14, lineHeight: 20},
  dismiss: {...typeScale.label, fontSize: 14},
});
