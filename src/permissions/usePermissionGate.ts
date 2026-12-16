import {useCallback, useEffect, useRef, useState} from 'react';
import {AppState, Linking} from 'react-native';
import {
  checkCallPermissions,
  requestCallPermissions,
  type MissingPermission,
} from './index';

export type GateBlock = {
  missing: MissingPermission[];
  needsSettings: boolean;
};

/**
 * Runs the permission flow before `onGranted`. When something required is
 * denied it exposes `block` for the UI. Coming back to the foreground
 * re-checks silently and continues automatically if everything is granted.
 */
export function usePermissionGate(
  onGranted: (action: string) => void,
  options: {notifications?: boolean} = {},
) {
  const [block, setBlock] = useState<GateBlock | null>(null);
  const pending = useRef<string | null>(null);
  const busy = useRef(false);
  const onGrantedRef = useRef(onGranted);
  onGrantedRef.current = onGranted;
  const optionsRef = useRef(options);
  optionsRef.current = options;

  const run = useCallback(async (action: string) => {
    if (busy.current) {
      return;
    }
    busy.current = true;
    pending.current = action;
    try {
      const result = await requestCallPermissions(optionsRef.current);
      if (result.granted) {
        pending.current = null;
        setBlock(null);
        onGrantedRef.current(action);
      } else {
        setBlock({
          missing: result.missing,
          needsSettings: result.canOpenSettingsOnly,
        });
      }
    } finally {
      busy.current = false;
    }
  }, []);

  /**
   * Native refused with E_PERMISSION: show the card for whatever JS sees as
   * missing (or a generic Settings hint when JS thinks everything is granted).
   */
  const show = useCallback(async (action: string) => {
    pending.current = action;
    const result = await checkCallPermissions();
    if (result.granted) {
      setBlock({
        missing: [
          {
            id: 'camera',
            title: 'Camera and microphone',
            reason: 'Cove could not use them. Check the app permissions in Settings.',
            neverAskAgain: true,
          },
        ],
        needsSettings: true,
      });
    } else {
      setBlock({missing: result.missing, needsSettings: false});
    }
  }, []);

  const retry = useCallback(() => {
    if (pending.current) {
      run(pending.current);
    }
  }, [run]);

  const openSettings = useCallback(() => {
    Linking.openSettings().catch(() => {});
  }, []);

  const dismiss = useCallback(() => {
    pending.current = null;
    setBlock(null);
  }, []);

  useEffect(() => {
    const sub = AppState.addEventListener('change', async state => {
      if (state !== 'active' || !pending.current || busy.current) {
        return;
      }
      const result = await checkCallPermissions();
      if (result.granted && pending.current) {
        run(pending.current);
      } else if (!result.granted) {
        setBlock(prev => ({
          missing: result.missing.map(m => ({
            ...m,
            neverAskAgain:
              prev?.missing.find(p => p.id === m.id)?.neverAskAgain ?? false,
          })),
          needsSettings: prev?.needsSettings ?? false,
        }));
      }
    });
    return () => sub.remove();
  }, [run]);

  return {block, run, show, retry, openSettings, dismiss};
}
