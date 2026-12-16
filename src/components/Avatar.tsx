import React from 'react';
import {StyleSheet, Text, View} from 'react-native';
import {alpha, colors} from '../theme';

type Props = {name: string | null; size?: number};

export function initialOf(name: string | null): string {
  const t = (name ?? '').trim();
  return t.length > 0 ? Array.from(t)[0].toUpperCase() : '?';
}

export function Avatar({name, size = 48}: Props) {
  return (
    <View
      style={[
        styles.circle,
        {width: size, height: size, borderRadius: size / 2},
      ]}>
      <Text style={[styles.text, {fontSize: Math.round(size * 0.42)}]}>{initialOf(name)}</Text>
    </View>
  );
}

const styles = StyleSheet.create({
  circle: {
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: alpha(colors.teal, 0.55),
    borderWidth: 1.5,
    borderColor: alpha(colors.sand, 0.18),
  },
  text: {color: colors.sand, fontWeight: '700'},
});
