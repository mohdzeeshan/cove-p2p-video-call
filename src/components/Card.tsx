import React, {type ReactNode} from 'react';
import {StyleSheet, View, type StyleProp, type ViewStyle} from 'react-native';
import {alpha, colors, radii, spacing} from '../theme';

type Props = {children: ReactNode; style?: StyleProp<ViewStyle>};

export function Card({children, style}: Props) {
  return <View style={[cardStyle, style]}>{children}</View>;
}

export const cardStyle: ViewStyle = {
  backgroundColor: colors.surface,
  borderRadius: radii.card,
  borderWidth: StyleSheet.hairlineWidth * 2,
  borderColor: alpha(colors.sand, 0.1),
  padding: spacing.lg,
};
