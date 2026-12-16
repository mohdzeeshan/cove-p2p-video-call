import React from 'react';
import {StyleSheet, View} from 'react-native';
import {alpha, colors} from '../theme';

type Props = {edge: 'top' | 'bottom'; height: number; strength?: number};

const STEPS = 32;

/** Dark edge gradient faked with stacked translucent bands. */
export function Scrim({edge, height, strength = 0.85}: Props) {
  return (
    <View
      pointerEvents="none"
      style={[styles.box, edge === 'top' ? styles.top : styles.bottom, {height}]}>
      {Array.from({length: STEPS}, (_, i) => {
        // i = 0 is the band at the screen edge (darkest).
        const o = strength * Math.pow(1 - i / STEPS, 2);
        return (
          <View
            key={i}
            style={{height: height / STEPS, backgroundColor: alpha(colors.ink, o)}}
          />
        );
      })}
    </View>
  );
}

const styles = StyleSheet.create({
  box: {position: 'absolute', left: 0, right: 0},
  top: {top: 0},
  bottom: {bottom: 0, flexDirection: 'column-reverse'},
});
