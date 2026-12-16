import type {Phase, Role} from '../core/types';

export type RouteName = 'Home' | 'HostLobby' | 'Discovery' | 'Room' | 'Outgoing' | 'Incoming' | 'Call';

/** The single place where phase + mode decide the screen. */
export function routeFor(s: {phase: Phase; mode: Role | null; callActive: boolean}): RouteName {
  if (s.mode === null) {
    return 'Home';
  }
  switch (s.phase) {
    case 'idle':
      return s.mode === 'client' ? 'Discovery' : 'Home';
    case 'hosting':
      return 'HostLobby';
    case 'connecting':
      return 'Discovery';
    case 'joined':
      return 'Room';
    case 'outgoing':
      return 'Outgoing';
    case 'incoming':
      return 'Incoming';
    case 'negotiating':
    case 'inCall':
      return 'Call';
    case 'reconnecting':
      return s.callActive ? 'Call' : 'Room';
  }
}
