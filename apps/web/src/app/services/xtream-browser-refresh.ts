import type { EnvironmentInjector } from '@angular/core';
import {
    XTREAM_DATA_SOURCE,
    XtreamApiService,
} from '@iptvnator/portal/xtream/data-access';
import { XtreamStore } from '@iptvnator/portal/xtream/data-access/store';

/**
 * Refresh of an Xtream source in the browser build: its catalog is held in
 * memory, so it is dropped and read again. The provider is asked first, so an
 * unreachable one leaves the lists on screen as they are.
 */
export async function refreshXtreamCatalogInBrowser(
    injector: EnvironmentInjector,
    playlistId: string
): Promise<void> {
    const dataSource = injector.get(XTREAM_DATA_SOURCE);
    const store = injector.get(XtreamStore);
    const playlist = await dataSource.getPlaylist(playlistId);
    if (!playlist) throw new Error('The Xtream source is not available.');
    await injector.get(XtreamApiService).getCategories(
        {
            serverUrl: playlist.serverUrl,
            username: playlist.username,
            password: playlist.password,
            userAgent: playlist.userAgent?.trim() || undefined,
        },
        'live'
    );

    const isOpen = () => store.playlistId() === playlistId;
    // Any other source downloads its lists when it is opened.
    if (!isOpen()) {
        dataSource.clearSessionCache(playlistId);
        return;
    }
    if (!store.isContentInitialized()) {
        // The first load is running, or it failed: then this is the retry.
        if (!store.activeImportSessionId())
            await store.retryContentInitialization();
        if (isOpen() && store.contentInitBlockReason())
            throw new Error('The Xtream catalog could not be loaded.');
        return;
    }
    const loaded = { ...store.contentLoadStateByType() };
    dataSource.clearSessionCache(playlistId);
    await store.reloadCategories(isOpen);
    await store.reloadCachedContent(isOpen);
    if (!isOpen()) return;
    // A list that failed goes back to idle and loads on its next visit.
    const current = store.contentLoadStateByType();
    const types = ['live', 'vod', 'series'] as const;
    if (types.some((type) => loaded[type] === 'ready' && current[type] !== 'ready'))
        throw new Error('A list of the Xtream catalog could not be loaded.');
}
