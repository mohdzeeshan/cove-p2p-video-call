import {PermissionsAndroid, Platform, type Permission} from 'react-native';

export type RequiredPermissionId = 'camera' | 'microphone' | 'localNetwork';

export type MissingPermission = {
  id: RequiredPermissionId;
  title: string;
  reason: string;
  neverAskAgain: boolean;
};

export type PermissionResult =
  | {granted: true}
  | {granted: false; missing: MissingPermission[]; canOpenSettingsOnly: boolean};

const LOCAL_NETWORK = 'android.permission.ACCESS_LOCAL_NETWORK' as Permission;
const POST_NOTIFICATIONS = 'android.permission.POST_NOTIFICATIONS' as Permission;

type Spec = {
  id: RequiredPermissionId;
  permission: Permission;
  title: string;
  reason: string;
};

function requiredSpecs(): Spec[] {
  const specs: Spec[] = [
    {
      id: 'camera',
      permission: PermissionsAndroid.PERMISSIONS.CAMERA,
      title: 'Camera',
      reason: 'The camera is needed so the other person can see you.',
    },
    {
      id: 'microphone',
      permission: PermissionsAndroid.PERMISSIONS.RECORD_AUDIO,
      title: 'Microphone',
      reason: 'The microphone is needed so the other person can hear you.',
    },
  ];
  if (Number(Platform.Version) >= 37) {
    specs.push({
      id: 'localNetwork',
      permission: LOCAL_NETWORK,
      title: 'Local network access',
      reason:
        'Local network access is needed to find and connect to the other phone on this Wi-Fi.',
    });
  }
  return specs;
}

/** Silent check, never shows a system dialog. */
export async function checkCallPermissions(): Promise<PermissionResult> {
  const missing: MissingPermission[] = [];
  for (const spec of requiredSpecs()) {
    const ok = await PermissionsAndroid.check(spec.permission);
    if (!ok) {
      missing.push({...spec, neverAskAgain: false});
    }
  }
  return missing.length === 0
    ? {granted: true}
    : {granted: false, missing, canOpenSettingsOnly: false};
}

/** Requests everything the call needs. Optional permissions never block. */
export async function requestCallPermissions(
  options: {notifications?: boolean} = {},
): Promise<PermissionResult> {
  const missing: MissingPermission[] = [];
  for (const spec of requiredSpecs()) {
    if (await PermissionsAndroid.check(spec.permission)) {
      continue;
    }
    let status: string;
    try {
      status = await PermissionsAndroid.request(spec.permission);
    } catch {
      status = 'denied';
    }
    if (status !== 'granted') {
      missing.push({
        id: spec.id,
        title: spec.title,
        reason: spec.reason,
        neverAskAgain: status === 'never_ask_again',
      });
    }
  }

  if (missing.length > 0) {
    return {
      granted: false,
      missing,
      canOpenSettingsOnly: missing.some(m => m.neverAskAgain),
    };
  }

  if (options.notifications !== false && Number(Platform.Version) >= 33) {
    try {
      await PermissionsAndroid.request(POST_NOTIFICATIONS);
    } catch {
      // Optional: ignore.
    }
  }
  return {granted: true};
}
