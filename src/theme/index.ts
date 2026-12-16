import type {TextStyle} from 'react-native';

/** Single source of truth for the Cove palette. Use only these (plus alpha()). */
export const colors = {
  ink: '#07151A',
  surface: '#0D1F26',
  raised: '#14303A',
  teal: '#14636A',
  deepTeal: '#0E4249',
  sand: '#F4EAD5',
  muted: '#8FB0B5',
  amber: '#FFB454',
  coral: '#EF4B4B',
  mint: '#5ED6A4',
} as const;

/** Returns `hex` (#RRGGBB) with the given opacity as an rgba() string. */
export function alpha(hex: string, opacity: number): string {
  const r = parseInt(hex.slice(1, 3), 16);
  const g = parseInt(hex.slice(3, 5), 16);
  const b = parseInt(hex.slice(5, 7), 16);
  return `rgba(${r}, ${g}, ${b}, ${opacity})`;
}

/** 8-pt scale (4 for hairline gaps). */
export const spacing = {xs: 4, sm: 8, md: 12, lg: 16, xl: 24, xxl: 32, xxxl: 48} as const;

export const radii = {sm: 8, md: 12, button: 16, card: 20, pill: 999} as const;

type TextToken = Pick<
  TextStyle,
  'fontSize' | 'lineHeight' | 'fontWeight' | 'letterSpacing'
>;

export const type = {
  display: {fontSize: 34, lineHeight: 40, fontWeight: '800', letterSpacing: -0.6},
  title: {fontSize: 22, lineHeight: 28, fontWeight: '700', letterSpacing: -0.2},
  body: {fontSize: 16, lineHeight: 24, fontWeight: '400', letterSpacing: 0},
  caption: {fontSize: 13, lineHeight: 18, fontWeight: '400', letterSpacing: 0.1},
  label: {fontSize: 15, lineHeight: 20, fontWeight: '600', letterSpacing: 0.2},
  wordmark: {fontSize: 30, lineHeight: 34, fontWeight: '900', letterSpacing: 1.2},
} as const satisfies Record<string, TextToken>;

export const shadow = {
  soft: {
    shadowColor: colors.ink,
    shadowOpacity: 0.35,
    shadowRadius: 12,
    shadowOffset: {width: 0, height: 6},
    elevation: 8,
  },
} as const;

export const fillAbsolute = {position: 'absolute', top: 0, left: 0, right: 0, bottom: 0} as const;
