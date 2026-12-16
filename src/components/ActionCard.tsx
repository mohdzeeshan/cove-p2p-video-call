import React from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';
import {alpha, colors, radii, shadow, spacing, type as typeScale} from '../theme';

type Props = {
  title: string;
  subtitle: string;
  variant: 'primary' | 'secondary';
  onPress: () => void;
};

export function Chevron({color, size = 9}: {color: string; size?: number}) {
  return (
    <View
      style={[
        styles.chevron,
        {
          width: size,
          height: size,
          borderColor: color,
          transform: [{rotate: '45deg'}, {translateX: -size / 4}, {translateY: size / 4}],
        },
      ]}
    />
  );
}

export function ActionCard({title, subtitle, variant, onPress}: Props) {
  const primary = variant === 'primary';
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel={`${title}. ${subtitle}`}
      onPress={onPress}
      style={({pressed}) => [
        styles.base,
        primary ? styles.primary : styles.secondary,
        pressed && (primary ? styles.primaryPressed : styles.secondaryPressed),
      ]}>
      <View style={styles.texts}>
        <Text style={[styles.title, {color: primary ? colors.ink : colors.sand}]}>{title}</Text>
        <Text style={[styles.sub, {color: primary ? alpha(colors.ink, 0.72) : colors.muted}]}>
          {subtitle}
        </Text>
      </View>
      <View
        style={[
          styles.arrow,
          {backgroundColor: primary ? alpha(colors.ink, 0.14) : alpha(colors.sand, 0.08)},
        ]}>
        <Chevron color={primary ? colors.ink : colors.sand} />
      </View>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  chevron: {borderTopWidth: 2.5, borderRightWidth: 2.5, borderRadius: 1},
  base: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.lg,
    minHeight: 88,
    borderRadius: radii.card,
    paddingVertical: spacing.lg,
    paddingHorizontal: spacing.xl,
  },
  primary: {backgroundColor: colors.amber, ...shadow.soft},
  primaryPressed: {backgroundColor: alpha(colors.amber, 0.85), transform: [{scale: 0.985}]},
  secondary: {
    backgroundColor: colors.surface,
    borderWidth: 1,
    borderColor: alpha(colors.sand, 0.14),
  },
  secondaryPressed: {backgroundColor: colors.raised, transform: [{scale: 0.985}]},
  texts: {flex: 1, gap: spacing.xs},
  title: {...typeScale.title},
  sub: {...typeScale.caption, fontSize: 14, lineHeight: 20},
  arrow: {
    width: 40,
    height: 40,
    borderRadius: 20,
    alignItems: 'center',
    justifyContent: 'center',
  },
});
