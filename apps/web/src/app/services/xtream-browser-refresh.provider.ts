import { EnvironmentInjector, inject, type Provider } from '@angular/core';
import {
    XTREAM_BROWSER_REFRESH,
    type XtreamBrowserRefresh,
} from '@iptvnator/services';

/** The Xtream data layer stays off the initial bundle: loaded on first use. */
export function provideXtreamBrowserRefresh(): Provider {
    return {
        provide: XTREAM_BROWSER_REFRESH,
        useFactory: (): XtreamBrowserRefresh => {
            const injector = inject(EnvironmentInjector);
            return async (playlistId) => {
                const { refreshXtreamCatalogInBrowser } =
                    await import('./xtream-browser-refresh');
                await refreshXtreamCatalogInBrowser(injector, playlistId);
            };
        },
    };
}
