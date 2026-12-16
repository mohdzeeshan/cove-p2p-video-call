import {Platform} from 'react-native';
import {create} from 'zustand';
import {DEFAULT_PORT} from './validation';

/** Small UI-only state shared between screens (not call state). */
type Prefill = {address: string; port: string; roomId: string};

type UiStore = {
  /** Display name typed on Home. */
  displayName: string;
  setDisplayName(name: string): void;
  /** Manual-connect sheet on the discovery screen. */
  manualOpen: boolean;
  manualPrefill: Prefill;
  openManual(prefill?: Partial<Prefill>): void;
  closeManual(): void;
};

export function defaultName(): string {
  const model = (Platform.constants as {Model?: string}).Model;
  return model && model.length > 0 ? model : 'My phone';
}

export const emptyPrefill: Prefill = {address: '', port: String(DEFAULT_PORT), roomId: ''};

export const useUiStore = create<UiStore>(set => ({
  displayName: defaultName(),
  setDisplayName: displayName => set({displayName}),
  manualOpen: false,
  manualPrefill: emptyPrefill,
  openManual: prefill => set({manualOpen: true, manualPrefill: {...emptyPrefill, ...prefill}}),
  closeManual: () => set({manualOpen: false}),
}));
