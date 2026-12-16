import React from 'react';
import type {StyleProp, ViewStyle} from 'react-native';

type Props = {
  source: 'local' | 'remote';
  /**
   * Mount the native view only when native reports a track (hasLocalVideo /
   * hasRemoteVideo). False renders nothing, so a missing native component
   * (old build, design preview) can never be touched.
   */
  active: boolean;
  mirror?: boolean;
  overlay?: boolean;
  objectFit?: 'cover' | 'contain';
  style?: StyleProp<ViewStyle>;
};

type NativeView = React.ComponentType<{
  source?: 'local' | 'remote';
  mirror?: boolean;
  overlay?: boolean;
  objectFit?: 'cover' | 'contain';
  style?: StyleProp<ViewStyle>;
}>;

let cached: NativeView | null | undefined;

/** Lazy lookup: importing the codegen component at module load would run its view-config lookup. */
function nativeView(): NativeView | null {
  if (cached === undefined) {
    try {
      cached = (require('../specs/CoveVideoViewNativeComponent') as {default: NativeView}).default;
    } catch {
      cached = null;
    }
  }
  return cached;
}

/** The native video surface; transparent until native attaches a track. */
export function VideoView({active, source, mirror, overlay, objectFit = 'cover', style}: Props) {
  if (!active) {
    return null;
  }
  const View = nativeView();
  if (!View) {
    return null;
  }
  return <View source={source} mirror={mirror} overlay={overlay} objectFit={objectFit} style={style} />;
}
