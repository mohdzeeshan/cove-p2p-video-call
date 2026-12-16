import React from 'react';
import {StyleSheet, View, type StyleProp, type ViewStyle} from 'react-native';
import {alpha, colors} from '../theme';

type Props = {
  size: number;
  color?: string;
  strength?: number;
  style?: StyleProp<ViewStyle>;
};

const STEPS = 24;

/** Soft radial glow faked with stacked translucent circles. */
export function Glow({size, color = colors.teal, strength = 0.03, style}: Props) {
  return (
    <View pointerEvents="none" style={[styles.box, {width: size, height: size}, style]}>
      {Array.from({length: STEPS}, (_, i) => {
        const d = size * (1 - i / STEPS);
        return (
          <View
            key={i}
            style={[
              styles.circle,
              {width: d, height: d, borderRadius: d / 2, backgroundColor: alpha(color, strength)},
            ]}
          />
        );
      })}
    </View>
  );
}

const styles = StyleSheet.create({
  box: {alignItems: 'center', justifyContent: 'center'},
  circle: {position: 'absolute'},
});
