import React, {useEffect} from 'react';
import {StyleSheet, View} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {useCallStore} from '../core/callStore';
import {spacing} from '../theme';
import {Banner} from './Banner';

const AUTO_DISMISS_MS = 4000;

/** Errors and "server stopped" stay until dismissed; the rest fade after ~4 s. */
const STICKY = new Set(['error', 'server-stopped']);
/** Shown permanently by the call screen's own banner. */
const HIDDEN = new Set(['audio-interrupted']);

/** Top banner fed by `notice`. Mounted once, above the navigator. */
export function NoticeToast() {
  const notice = useCallStore(s => s.notice);
  const dismiss = useCallStore(s => s.dismissNotice);
  const pip = useCallStore(s => s.pictureInPicture);
  const insets = useSafeAreaInsets();
  const id = notice?.id;
  const kind = notice?.kind;

  useEffect(() => {
    if (id === undefined || !kind) {
      return undefined;
    }
    if (HIDDEN.has(kind)) {
      dismiss();
      return undefined;
    }
    if (STICKY.has(kind)) {
      return undefined;
    }
    const t = setTimeout(dismiss, AUTO_DISMISS_MS);
    return () => clearTimeout(t);
  }, [id, kind, dismiss]);

  if (!notice || pip || HIDDEN.has(notice.kind)) {
    return null;
  }
  const tone = notice.kind === 'error' ? 'error' : notice.kind === 'server-stopped' || notice.kind === 'peer-left' ? 'warning' : 'info';
  return (
    <View
      pointerEvents="box-none"
      style={[styles.wrap, {top: insets.top + spacing.sm, left: insets.left + spacing.lg, right: insets.right + spacing.lg}]}>
      <Banner text={notice.message} tone={tone} onDismiss={dismiss} />
    </View>
  );
}

const styles = StyleSheet.create({wrap: {position: 'absolute', zIndex: 50}});
