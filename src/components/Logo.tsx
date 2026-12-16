import React from 'react';
import {Image, StyleSheet, Text, View} from 'react-native';
import {APP_NAME} from '../brand';
import {colors, type as typeScale} from '../theme';

type Props = {
  size?: number;
  wordmark?: boolean;
};

const MARK = require('../assets/brand/cove-mark.png');

export function Logo({size = 48, wordmark = false}: Props) {
  const mark = (
    <Image
      source={MARK}
      style={{width: size, height: size}}
      resizeMode="contain"
      accessibilityIgnoresInvertColors
      accessibilityLabel={`${APP_NAME} logo`}
    />
  );
  if (!wordmark) {
    return mark;
  }
  return (
    <View style={styles.row}>
      {mark}
      <Text
        style={[
          styles.word,
          {fontSize: Math.round(size * 0.62), lineHeight: Math.round(size * 0.7)},
        ]}>
        {APP_NAME.toLowerCase()}
      </Text>
    </View>
  );
}

const styles = StyleSheet.create({
  row: {flexDirection: 'row', alignItems: 'center', gap: 4},
  word: {
    color: colors.sand,
    fontWeight: typeScale.wordmark.fontWeight,
    letterSpacing: typeScale.wordmark.letterSpacing,
  },
});
