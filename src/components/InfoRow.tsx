import React from 'react';
import {StyleSheet, Text, View} from 'react-native';
import {alpha, colors, spacing, type as typeScale} from '../theme';

type Props = {label: string; value: string; mono?: boolean; last?: boolean};

/** "Label ........ value" row used inside cards. */
export function InfoRow({label, value, mono = false, last = false}: Props) {
  return (
    <View style={[styles.row, !last && styles.divider]}>
      <Text style={styles.label}>{label}</Text>
      <Text style={[styles.value, mono && styles.mono]} numberOfLines={1} selectable>
        {value}
      </Text>
    </View>
  );
}

export const MONO = 'monospace';

const styles = StyleSheet.create({
  row: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: spacing.lg,
    minHeight: 52,
  },
  divider: {borderBottomWidth: 1, borderBottomColor: alpha(colors.sand, 0.08)},
  label: {...typeScale.body, color: colors.muted},
  value: {...typeScale.title, fontSize: 18, color: colors.sand, flexShrink: 1},
  mono: {fontFamily: MONO, letterSpacing: 0.5},
});
