import {routeFor, type RouteName} from '../routes';
import {validateManual, normalizeRoomId, isIPv4, parsePort} from '../../core/validation';
import {describeLastCall} from '../../core/format';

describe('routeFor', () => {
  const r = (phase: never, mode: 'host' | 'client' | null, callActive = false) =>
    routeFor({phase, mode, callActive});
  it('maps phase and mode to screens', () => {
    const table: Array<[string, 'host' | 'client' | null, boolean, RouteName]> = [
      ['idle', null, false, 'Home'],
      ['idle', 'client', false, 'Discovery'],
      ['idle', 'host', false, 'Home'],
      ['hosting', 'host', false, 'HostLobby'],
      ['connecting', 'client', false, 'Discovery'],
      ['joined', 'client', false, 'Room'],
      ['joined', 'host', false, 'Room'],
      ['outgoing', 'client', false, 'Outgoing'],
      ['incoming', 'host', false, 'Incoming'],
      ['negotiating', 'client', true, 'Call'],
      ['inCall', 'host', true, 'Call'],
      ['reconnecting', 'client', true, 'Call'],
      ['reconnecting', 'client', false, 'Room'],
      ['inCall', null, true, 'Home'],
    ];
    for (const [phase, mode, active, route] of table) {
      expect(r(phase as never, mode, active)).toBe(route);
    }
  });
});

describe('validation', () => {
  it('validates IPv4 and ports', () => {
    expect(isIPv4('192.168.1.20')).toBe(true);
    expect(isIPv4('192.168.1.256')).toBe(false);
    expect(isIPv4('192.168.1')).toBe(false);
    expect(isIPv4('a.b.c.d')).toBe(false);
    expect(parsePort('47800')).toBe(47800);
    expect(parsePort('0')).toBeNull();
    expect(parsePort('65536')).toBeNull();
    expect(parsePort('')).toBeNull();
  });
  it('uppercases and trims room ids, reports errors', () => {
    expect(normalizeRoomId(' ab c-d2e3f4 ')).toBe('ABCD2E');
    expect(validateManual({address: '10.0.0.2', port: '47800', roomId: 'abcd23'})).toEqual({});
    expect(Object.keys(validateManual({address: 'x', port: '0', roomId: 'ab'})).sort()).toEqual([
      'address',
      'port',
      'roomId',
    ]);
  });
});

describe('describeLastCall', () => {
  it('formats the variants', () => {
    expect(describeLastCall({kind: 'call-ended-local', peerName: 'Maya', durationMs: 134000}).title).toBe(
      'Call ended · 02:14',
    );
    expect(describeLastCall({kind: 'call-rejected', peerName: 'Maya', durationMs: 0}).title).toBe(
      'Maya declined the call',
    );
    expect(describeLastCall({kind: 'call-unanswered', peerName: '', durationMs: 0}).title).toBe('No answer');
    expect(describeLastCall({kind: 'connection-lost', peerName: '', durationMs: 0}).title).toBe('Connection lost');
  });
});
