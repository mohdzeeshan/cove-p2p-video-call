import type {NoticeKind} from './types';

export function formatDuration(totalSeconds: number): string {
  const s = Math.max(0, Math.floor(totalSeconds));
  const mm = Math.floor(s / 60);
  const ss = s % 60;
  const pad = (n: number) => (n < 10 ? `0${n}` : String(n));
  return mm >= 60 ? `${Math.floor(mm / 60)}:${pad(mm % 60)}:${pad(ss)}` : `${pad(mm)}:${pad(ss)}`;
}

export type LastCall = {kind: NoticeKind; peerName: string; durationMs: number};

/** Title/subtitle/tone of the "last call" summary card. */
export function describeLastCall(call: LastCall): {
  title: string;
  subtitle: string;
  tone: 'neutral' | 'warning' | 'error';
} {
  const peer = call.peerName || 'The other phone';
  const sub = call.peerName ? `with ${call.peerName}` : '';
  switch (call.kind) {
    case 'call-ended-local':
    case 'call-ended-remote':
      return {
        title: call.durationMs > 0 ? `Call ended · ${formatDuration(call.durationMs / 1000)}` : 'Call ended',
        subtitle: sub,
        tone: 'neutral',
      };
    case 'call-rejected':
      return {title: `${peer} declined the call`, subtitle: '', tone: 'warning'};
    case 'call-cancelled':
      return {title: `${peer} cancelled the call`, subtitle: '', tone: 'neutral'};
    case 'call-unanswered':
      return {title: 'No answer', subtitle: sub, tone: 'warning'};
    case 'call-failed':
      return {title: 'Call failed', subtitle: 'The call could not be set up. Try again.', tone: 'error'};
    case 'connection-lost':
      return {
        title: 'Connection lost',
        subtitle: 'Check that both phones are on the same Wi-Fi.',
        tone: 'error',
      };
    default:
      return {title: 'Call ended', subtitle: sub, tone: 'neutral'};
  }
}
