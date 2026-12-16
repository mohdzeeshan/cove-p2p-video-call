import React from 'react';
import {StyleSheet, Text, View} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {useShallow} from 'zustand/react/shallow';
import {Avatar} from '../components/Avatar';
import {Button} from '../components/Button';
import {Glow} from '../components/Glow';
import {Ripple} from '../components/Ripple';
import {Scrim} from '../components/Scrim';
import {VideoView} from '../components/VideoView';
import {useCallStore} from '../core/callStore';
import {colors, fillAbsolute, spacing, type as typeScale} from '../theme';

const textShadow = {textShadowColor: 'rgba(0,0,0,0.75)', textShadowRadius: 8, textShadowOffset: {width: 0, height: 1}};

/** Client is ringing the host: own camera preview full screen, cancel button. */
export function OutgoingScreen() {
  const insets = useSafeAreaInsets();
  const {peerName, serviceName, hasLocalVideo, facing} = useCallStore(
    useShallow(s => ({
      peerName: s.peerName,
      serviceName: s.serviceName,
      hasLocalVideo: s.hasLocalVideo,
      facing: s.facing,
    })),
  );
  const endCall = useCallStore(s => s.endCall);
  const peer = peerName || serviceName || 'the host';

  return (
    <View style={styles.root}>
      <View pointerEvents="none" style={styles.glow}>
        <Glow size={620} color={colors.teal} strength={0.03} />
      </View>
      <VideoView source="local" active={hasLocalVideo} mirror={facing === 'front'} style={StyleSheet.absoluteFill} />
      <Scrim edge="top" height={260} strength={0.75} />
      <Scrim edge="bottom" height={340} strength={0.85} />

      <View style={[styles.center, {paddingTop: insets.top + spacing.xl}]} pointerEvents="none">
        <Ripple size={300} core={112} color={colors.amber}>
          <Avatar name={peer} size={112} />
        </Ripple>
        <View style={styles.texts} accessible accessibilityLiveRegion="polite" accessibilityLabel={`Calling ${peer}`}>
          <Text style={styles.name} numberOfLines={2} adjustsFontSizeToFit minimumFontScale={0.7}>
            {peer}
          </Text>
          <Text style={styles.status}>Calling…</Text>
        </View>
      </View>

      <View
        style={[
          styles.bottom,
          {paddingBottom: insets.bottom + spacing.xl, paddingLeft: insets.left + spacing.xl, paddingRight: insets.right + spacing.xl},
        ]}>
        <Button label="Cancel" variant="danger" onPress={() => endCall()} style={styles.cancel} />
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  root: {flex: 1, backgroundColor: colors.ink},
  glow: {...fillAbsolute, alignItems: 'center', justifyContent: 'center'},
  center: {...fillAbsolute, alignItems: 'center', justifyContent: 'center', gap: spacing.sm, paddingBottom: 120},
  texts: {alignItems: 'center', gap: spacing.xs, alignSelf: 'stretch', paddingHorizontal: spacing.xl},
  name: {...typeScale.display, fontSize: 30, lineHeight: 36, color: colors.sand, textAlign: 'center', ...textShadow},
  status: {...typeScale.body, color: colors.sand, ...textShadow},
  bottom: {position: 'absolute', left: 0, right: 0, bottom: 0, alignItems: 'center'},
  cancel: {width: '100%', maxWidth: 360, minHeight: 60},
});
