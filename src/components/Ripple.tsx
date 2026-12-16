import React, {useEffect, useRef, type ReactNode} from 'react';
import {Animated, Easing, StyleSheet, View} from 'react-native';
import {alpha, colors} from '../theme';

type Props = {
  /** Outer diameter the rings expand to. */
  size: number;
  /** Diameter of the still centre (rings start here). */
  core?: number;
  color?: string;
  rings?: number;
  duration?: number;
  children?: ReactNode;
};

/** Concentric rings pulsing outward (native-driven, staggered loop). */
export function Ripple({
  size,
  core = size * 0.35,
  color = colors.amber,
  rings = 3,
  duration = 2400,
  children,
}: Props) {
  const values = useRef(Array.from({length: rings}, () => new Animated.Value(0))).current;

  useEffect(() => {
    const anims = values.map((v, i) =>
      Animated.sequence([
        Animated.delay((duration / rings) * i),
        Animated.loop(
          Animated.timing(v, {
            toValue: 1,
            duration,
            easing: Easing.out(Easing.quad),
            useNativeDriver: true,
          }),
        ),
      ]),
    );
    anims.forEach(a => a.start());
    return () => anims.forEach(a => a.stop());
  }, [values, duration, rings]);

  const startScale = core / size;
  return (
    <View style={[styles.box, {width: size, height: size}]}>
      {values.map((v, i) => (
        <Animated.View
          key={i}
          pointerEvents="none"
          style={[
            styles.ring,
            {
              width: size,
              height: size,
              borderRadius: size / 2,
              borderColor: color,
              backgroundColor: alpha(color, 0.035),
              opacity: v.interpolate({inputRange: [0, 0.15, 1], outputRange: [0, 0.7, 0]}),
              transform: [
                {scale: v.interpolate({inputRange: [0, 1], outputRange: [startScale, 1]})},
              ],
            },
          ]}
        />
      ))}
      {children}
    </View>
  );
}

const styles = StyleSheet.create({
  box: {alignItems: 'center', justifyContent: 'center'},
  ring: {position: 'absolute', borderWidth: 1.5},
});
