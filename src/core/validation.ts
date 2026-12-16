export const DEFAULT_PORT = 47800;
export const ROOM_ID_LENGTH = 6;

export function isIPv4(value: string): boolean {
  const parts = value.trim().split('.');
  return (
    parts.length === 4 &&
    parts.every(p => /^\d{1,3}$/.test(p) && Number(p) <= 255)
  );
}

/** Port 1-65535 from user text, or null. */
export function parsePort(value: string): number | null {
  const t = value.trim();
  if (!/^\d{1,5}$/.test(t)) {
    return null;
  }
  const n = Number(t);
  return n >= 1 && n <= 65535 ? n : null;
}

export function normalizeRoomId(value: string): string {
  return value.replace(/[^A-Za-z0-9]/g, '').toUpperCase().slice(0, ROOM_ID_LENGTH);
}

export type ManualErrors = {address?: string; port?: string; roomId?: string};

export function validateManual(input: {address: string; port: string; roomId: string}): ManualErrors {
  const errors: ManualErrors = {};
  if (!isIPv4(input.address)) {
    errors.address = 'Enter an IPv4 address like 192.168.1.20';
  }
  if (parsePort(input.port) === null) {
    errors.port = 'Port must be 1-65535';
  }
  if (normalizeRoomId(input.roomId).length !== ROOM_ID_LENGTH) {
    errors.roomId = `Room ID is ${ROOM_ID_LENGTH} characters`;
  }
  return errors;
}
