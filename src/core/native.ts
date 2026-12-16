/**
 * Typed access to the native CoveCall TurboModule.
 *
 * The spec file itself uses getEnforcing (crashes at import when the module
 * is missing), so this wrapper imports only its types and looks the module up
 * with `TurboModuleRegistry.get`. When it is missing (old APK, Jest) a stub is
 * exported: every method rejects with E_UNAVAILABLE and event subscriptions
 * are no-ops.
 */
import {TurboModuleRegistry} from 'react-native';
import type {Spec} from '../specs/NativeCoveCall';

export type {
  CallNotice,
  CallSnapshot,
  HostFoundEvent,
  HostLostEvent,
  ServerInfo,
} from '../specs/NativeCoveCall';

class UnavailableError extends Error {
  code = 'E_UNAVAILABLE';
  constructor() {
    super('The call engine is not available in this build');
  }
}

const reject = () => Promise.reject(new UnavailableError());
const noSubscription = () => ({remove: () => {}});

const stub = {
  startLocalServer: reject,
  stopLocalServer: reject,
  acceptCall: reject,
  rejectCall: reject,
  startDiscovery: reject,
  stopDiscovery: reject,
  connectToHost: reject,
  disconnectFromHost: reject,
  startVideoCall: reject,
  endCall: reject,
  switchCamera: reject,
  toggleMicrophone: reject,
  toggleCamera: reject,
  setSpeakerOn: reject,
  setAudioRoute: reject,
  enterPictureInPicture: reject,
  getState: reject,
  shutdown: reject,
  onStateChanged: noSubscription,
  onNotice: noSubscription,
  onHostFound: noSubscription,
  onHostLost: noSubscription,
} as unknown as Spec;

const real = TurboModuleRegistry.get<Spec>('CoveCall');

if (real == null) {
  console.warn('[cove] CoveCall native module not found; call features are disabled');
}

export const nativeAvailable = real != null;
export const CoveCall: Spec = real ?? stub;
