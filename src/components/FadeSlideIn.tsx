import React, {useEffect, useRef, type ReactNode} from 'react';
import {Animated, Easing, type StyleProp, type ViewStyle} from 'react-native';

type Props = {
  children: ReactNode;
  delay?: number;
  distance?: number;
  style?: StyleProp<ViewStyle>;
};

/** Fade + slide-up entrance (native driver, 260ms). */
export function FadeSlideIn({children, delay = 0, distance = 16, style}: Props) {
  const v = useRef(new Animated.Value(0)).current;
  useEffect(() => {
    const anim = Animated.timing(v, {
      toValue: 1,
      duration: 260,
      delay,
      easing: Easing.out(Easing.cubic),
      useNativeDriver: true,
    });
    anim.start();
    return () => anim.stop();
  }, [v, delay]);
  return (
    <Animated.View
      style={[
        style,
        {
          opacity: v,
          transform: [{translateY: v.interpolate({inputRange: [0, 1], outputRange: [distance, 0]})}],
        },
      ]}>
      {children}
    </Animated.View>
  );
}
