import type {AudioRoute} from '../core/types';
import type {GlyphKind} from './ControlBar';

export const ROUTE_LABEL: Record<AudioRoute, string> = {
  speaker: 'Speaker',
  earpiece: 'Phone',
  wired: 'Headset',
  bluetooth: 'Bluetooth',
};

export const ROUTE_GLYPH: Record<AudioRoute, GlyphKind> = {
  speaker: 'speaker',
  earpiece: 'earpiece',
  wired: 'headset',
  bluetooth: 'bluetooth',
};
