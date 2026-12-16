import React from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import {useCallStore} from '../core/callStore';
import {describeLastCall} from '../core/format';
import {alpha, colors, radii, spacing, type as typeScale} from '../theme';

const toneColor = {neutral: colors.mint, warning: colors.amber, error: colors.coral} as const;

/** Dismissible summary of the last finished call. Renders nothing when there is none. */
export function LastCallCard() {
  const lastCall = useCallStore(s => s.lastCall);
  const dismiss = useCallStore(s => s.dismissLastCall);
  if (!lastCall) {
    return null;
  }
  const d = describeLastCall(lastCall);
  const c = toneColor[d.tone];
  return (
    <View style={[styles.card, {borderColor: alpha(c, 0.4)}]} accessibilityLiveRegion="polite">
      <View style={[styles.bar, {backgroundColor: c}]} />
      <View style={styles.texts}>
        <Text style={styles.title}>{d.title}</Text>
        {d.subtitle ? <Text style={styles.sub}>{d.subtitle}</Text> : null}
      </View>
      <Pressable accessibilityRole="button" accessibilityLabel="Dismiss call summary" hitSlop={12} onPress={dismiss}>
        <Text style={[styles.dismiss, {color: c}]}>Dismiss</Text>
      </Pressable>
    </View>
  );
}

const styles = StyleSheet.create({
  card: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.md,
    backgroundColor: colors.surface,
    borderWidth: 1,
    borderRadius: radii.card,
    paddingVertical: spacing.md,
    paddingHorizontal: spacing.lg,
  },
  bar: {width: 4, alignSelf: 'stretch', borderRadius: 2},
  texts: {flex: 1, gap: 2},
  title: {...typeScale.label, fontSize: 16, color: colors.sand},
  sub: {...typeScale.caption, color: colors.muted},
  dismiss: {...typeScale.label, fontSize: 14},
});
