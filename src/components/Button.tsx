import React from 'react';
import {Pressable, StyleSheet, Text, type StyleProp, type ViewStyle} from 'react-native';
import {alpha, colors, radii, spacing, type as typeScale} from '../theme';

type Variant = 'primary' | 'secondary' | 'ghost' | 'danger';

type Props = {
  label: string;
  onPress: () => void;
  variant?: Variant;
  disabled?: boolean;
  style?: StyleProp<ViewStyle>;
  accessibilityLabel?: string;
};

const labelColor: Record<Variant, string> = {
  primary: colors.ink,
  secondary: colors.sand,
  ghost: colors.sand,
  danger: colors.sand,
};

export function Button({
  label,
  onPress,
  variant = 'primary',
  disabled = false,
  style,
  accessibilityLabel,
}: Props) {
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel={accessibilityLabel ?? label}
      accessibilityState={{disabled}}
      disabled={disabled}
      onPress={onPress}
      style={({pressed}) => [
        styles.base,
        styles[variant],
        pressed && pressedStyle[variant],
        disabled && styles.disabled,
        style,
      ]}>
      <Text style={[styles.label, {color: labelColor[variant]}]}>{label}</Text>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  base: {
    minHeight: 52,
    borderRadius: radii.button,
    paddingHorizontal: spacing.xl,
    alignItems: 'center',
    justifyContent: 'center',
  },
  primary: {backgroundColor: colors.amber},
  secondary: {
    backgroundColor: colors.surface,
    borderWidth: 1,
    borderColor: alpha(colors.sand, 0.16),
  },
  ghost: {backgroundColor: 'transparent'},
  danger: {backgroundColor: colors.coral},
  disabled: {opacity: 0.4},
  label: {...typeScale.label, fontSize: 16},
});

const pressedStyle: Record<Variant, ViewStyle> = {
  primary: {backgroundColor: alpha(colors.amber, 0.82), transform: [{scale: 0.98}]},
  secondary: {backgroundColor: colors.raised, transform: [{scale: 0.98}]},
  ghost: {backgroundColor: alpha(colors.sand, 0.08)},
  danger: {backgroundColor: alpha(colors.coral, 0.82), transform: [{scale: 0.98}]},
};
