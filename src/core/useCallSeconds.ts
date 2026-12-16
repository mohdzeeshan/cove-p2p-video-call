import {useEffect, useState} from 'react';

/** Seconds since `startedAtMs` (0 = no call yet -> null). Ticks once a second. */
export function useCallSeconds(startedAtMs: number): number | null {
  const [, setTick] = useState(0);
  useEffect(() => {
    if (startedAtMs <= 0) {
      return undefined;
    }
    const id = setInterval(() => setTick(t => t + 1), 1000);
    return () => clearInterval(id);
  }, [startedAtMs]);
  return startedAtMs > 0 ? Math.max(0, Math.floor((Date.now() - startedAtMs) / 1000)) : null;
}
