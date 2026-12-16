import React from 'react';
import {StyleSheet, Text, View} from 'react-native';
import type {GateBlock} from '../permissions/usePermissionGate';
import {alpha, colors, spacing, type as typeScale} from '../theme';
import {Banner} from './Banner';
import {Button} from './Button';
import {Card} from './Card';

type Props = {
  block: GateBlock;
  onRetry: () => void;
  onSettings: () => void;
  onDismiss: () => void;
};

/** "Permission needed" card shown when the permission gate is blocked. */
export function PermissionCard({block, onRetry, onSettings, onDismiss}: Props) {
  return (
    <Card style={styles.block}>
      <View style={styles.head}>
        <View style={styles.lock}>
          <View style={styles.lockShackle} />
          <View style={styles.lockBody} />
        </View>
        <View style={styles.titles}>
          <Text style={styles.title}>Permission needed</Text>
          <Text style={styles.lead}>Cove needs these to start a call.</Text>
        </View>
      </View>
      {block.missing.map(m => (
        <View key={m.id} style={styles.row}>
          <View style={styles.dot} />
          <Text style={styles.text}>
            <Text style={styles.strong}>{m.title}. </Text>
            {m.reason}
          </Text>
        </View>
      ))}
      {block.needsSettings ? <Banner text="Enable the permission in Settings, then come back to this app." /> : null}
      <View style={styles.actions}>
        {block.needsSettings ? (
          <Button label="Open settings" onPress={onSettings} />
        ) : (
          <Button label="Try again" onPress={onRetry} />
        )}
        <Button label="Not now" variant="ghost" onPress={onDismiss} />
      </View>
    </Card>
  );
}

const styles = StyleSheet.create({
  block: {gap: spacing.md, borderColor: alpha(colors.amber, 0.4)},
  head: {flexDirection: 'row', alignItems: 'center', gap: spacing.md},
  titles: {flex: 1},
  title: {...typeScale.title, color: colors.sand},
  lead: {...typeScale.caption, color: colors.muted},
  row: {flexDirection: 'row', gap: spacing.md, alignItems: 'flex-start'},
  dot: {width: 6, height: 6, borderRadius: 3, backgroundColor: colors.amber, marginTop: 9},
  text: {...typeScale.body, flex: 1, color: colors.sand},
  strong: {fontWeight: '700'},
  actions: {gap: spacing.sm, marginTop: spacing.xs},
  lock: {
    width: 48,
    height: 48,
    borderRadius: 24,
    backgroundColor: alpha(colors.amber, 0.16),
    alignItems: 'center',
    justifyContent: 'center',
  },
  lockShackle: {
    width: 14,
    height: 12,
    borderWidth: 3,
    borderBottomWidth: 0,
    borderTopLeftRadius: 7,
    borderTopRightRadius: 7,
    borderColor: colors.amber,
  },
  lockBody: {width: 22, height: 14, borderRadius: 4, backgroundColor: colors.amber},
});
