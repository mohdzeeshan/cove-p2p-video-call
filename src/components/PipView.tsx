import React from 'react';
import {StyleSheet, useWindowDimensions, View} from 'react-native';
import {useShallow} from 'zustand/react/shallow';
import {useCallStore} from '../core/callStore';
import {colors, fillAbsolute} from '../theme';
import {Avatar} from './Avatar';
import {VideoView} from './VideoView';

/**
 * Content of the system picture-in-picture window: the remote video (or the
 * peer's avatar) and nothing else. Rendered by the navigator above whatever
 * screen is mounted; the Call screen unmounts its own remote video meanwhile
 * so only one native surface shows the remote track.
 */
export function PipView() {
  const {hasRemoteVideo, remoteCameraEnabled, peerName} = useCallStore(
    useShallow(s => ({
      hasRemoteVideo: s.hasRemoteVideo,
      remoteCameraEnabled: s.remoteCameraEnabled,
      peerName: s.peerName,
    })),
  );
  const {width, height} = useWindowDimensions();
  const showVideo = hasRemoteVideo && remoteCameraEnabled;
  const size = Math.max(24, Math.round(Math.min(width, height) * 0.5));
  return (
    <View style={styles.root} testID="pip-view">
      {showVideo ? null : <Avatar name={peerName} size={size} />}
      <VideoView source="remote" active={showVideo} style={StyleSheet.absoluteFill} />
    </View>
  );
}

const styles = StyleSheet.create({
  root: {
    ...fillAbsolute,
    zIndex: 200,
    elevation: 200,
    backgroundColor: colors.ink,
    alignItems: 'center',
    justifyContent: 'center',
  },
});
