import { InjectionToken } from '@angular/core';

/**
 * Downloads an Xtream source again where its catalog lives in memory only (the
 * browser build, which the Android TV shell runs). Rejects when the provider
 * did not answer or a list could not be loaded.
 *
 * Provided by the application, which may load the Xtream data layer on demand;
 * the Sources page and the source switcher must not pull it in. The desktop
 * app keeps its own refresh, which rewrites the SQLite catalog.
 */
export type XtreamBrowserRefresh = (playlistId: string) => Promise<void>;

export const XTREAM_BROWSER_REFRESH = new InjectionToken<XtreamBrowserRefresh>(
    'XTREAM_BROWSER_REFRESH'
);
