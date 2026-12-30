import { create } from 'zustand';
import { defaults } from './protocol';

/** The app's settings for Home, links and add-on requests: the built-in ones. No server is asked for others. */
export const useRemoteConfig = create(() => ({ config: defaults() }));
export const currentConfig = () => useRemoteConfig.getState().config;
