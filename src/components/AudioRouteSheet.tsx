import React from 'react';
import {Modal, Pressable, StyleSheet, Text, View} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {useCallStore} from '../core/callStore';
import type {AudioRoute} from '../core/types';
import {alpha, colors, radii, spacing, type as typeScale} from '../theme';
import {ROUTE_GLYPH, ROUTE_LABEL} from './audioRoutes';
import {Glyph} from './ControlBar';

type Props = {
  visible: boolean;
  routes: AudioRoute[];
  current: AudioRoute;
  onSelect: (route: AudioRoute) => void;
  onClose: () => void;
};

/** Bottom sheet "Audio output": pick where call audio plays. Hidden in PiP. */
export function AudioRouteSheet({visible, routes, current, onSelect, onClose}: Props) {
  const insets = useSafeAreaInsets();
  const pip = useCallStore(s => s.pictureInPicture);
  return (
    <Modal
      visible={visible && !pip}
      transparent
      animationType="slide"
      onRequestClose={onClose}
      statusBarTranslucent
      supportedOrientations={['portrait', 'landscape']}>
      <View style={styles.backdrop}>
        <Pressable style={styles.dismissArea} onPress={onClose} accessibilityLabel="Close" />
        <View style={[styles.sheet, {paddingBottom: insets.bottom + spacing.lg}]}>
          <View style={styles.grabber} />
          <Text style={styles.title} accessibilityRole="header">
            Audio output
          </Text>
          <View style={styles.list}>
            {routes.map(r => {
              const selected = r === current;
              return (
                <Pressable
                  key={r}
                  accessibilityRole="radio"
                  accessibilityLabel={ROUTE_LABEL[r]}
                  accessibilityState={{selected, checked: selected}}
                  onPress={() => onSelect(r)}
                  style={({pressed}) => [styles.row, selected && styles.rowSelected, pressed && styles.rowPressed]}>
                  <View style={styles.glyph}>
                    <Glyph kind={ROUTE_GLYPH[r]} c={selected ? colors.amber : colors.sand} />
                  </View>
                  <Text style={[styles.label, selected && styles.labelSelected]}>{ROUTE_LABEL[r]}</Text>
                  {selected ? <View style={styles.check} /> : null}
                </Pressable>
              );
            })}
          </View>
        </View>
      </View>
    </Modal>
  );
}

const styles = StyleSheet.create({
  backdrop: {flex: 1, justifyContent: 'flex-end', backgroundColor: alpha(colors.ink, 0.75)},
  dismissArea: {flex: 1},
  sheet: {
    backgroundColor: colors.surface,
    borderTopLeftRadius: 28,
    borderTopRightRadius: 28,
    padding: spacing.xl,
    gap: spacing.md,
    width: '100%',
    maxWidth: 560,
    alignSelf: 'center',
  },
  grabber: {
    alignSelf: 'center',
    width: 40,
    height: 4,
    borderRadius: 2,
    backgroundColor: alpha(colors.sand, 0.2),
    marginBottom: spacing.sm,
  },
  title: {...typeScale.title, color: colors.sand},
  list: {gap: spacing.sm},
  row: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.lg,
    minHeight: 56,
    paddingHorizontal: spacing.lg,
    borderRadius: radii.button,
    backgroundColor: colors.raised,
    borderWidth: 1.5,
    borderColor: 'transparent',
  },
  rowSelected: {borderColor: alpha(colors.amber, 0.6)},
  rowPressed: {backgroundColor: colors.deepTeal},
  glyph: {width: 28, alignItems: 'center'},
  label: {...typeScale.label, fontSize: 17, flex: 1, color: colors.sand},
  labelSelected: {color: colors.amber},
  check: {
    width: 11,
    height: 19,
    marginRight: spacing.xs,
    borderRightWidth: 3,
    borderBottomWidth: 3,
    borderColor: colors.amber,
    transform: [{rotate: '45deg'}, {translateY: -3}],
  },
});
