/**
 * Codegen spec for the native video surface (Fabric component, Kotlin).
 *
 * The view wraps a WebRTC SurfaceViewRenderer. It never receives a stream id
 * from JS: native attaches it to the current local or remote video track of
 * the single call the CoveCall module owns, and re-attaches by itself when
 * the track changes (camera switch, reconnect, new call). An unattached view
 * is transparent, so the JS placeholder behind it shows through.
 */
import type {CodegenTypes, HostComponent, ViewProps} from 'react-native';
import {codegenNativeComponent} from 'react-native';

export interface NativeProps extends ViewProps {
  /** Which track to render. */
  source?: CodegenTypes.WithDefault<'local' | 'remote', 'remote'>;
  /** Mirror horizontally (front-camera self view). */
  mirror?: boolean;
  /** 'cover' fills and crops; 'contain' letterboxes. */
  objectFit?: CodegenTypes.WithDefault<'cover' | 'contain', 'cover'>;
  /**
   * Draw above other video surfaces (the picture-in-picture self view over
   * the full-screen remote view): setZOrderMediaOverlay(true).
   */
  overlay?: boolean;
}

export default codegenNativeComponent<NativeProps>(
  'CoveVideoView',
) as HostComponent<NativeProps>;
