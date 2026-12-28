import type { EnvironmentInjector } from '@angular/core';
import {
    XTREAM_DATA_SOURCE,
    XtreamApiService,
} from '@iptvnator/portal/xtream/data-access';
import { XtreamStore } from '@iptvnator/portal/xtream/data-access/store';
import { refreshXtreamCatalogInBrowser } from './xtream-browser-refresh';

describe('refreshXtreamCatalogInBrowser', () => {
    function setup(openId = 'source-1', initialized = true) {
        const calls: string[] = [];
        let states = { live: 'ready', vod: 'ready', series: 'idle' };
        const store = {
            playlistId: () => openId,
            isContentInitialized: () => initialized,
            activeImportSessionId: () => null,
            contentInitBlockReason: jest.fn((): string | null => null),
            contentLoadStateByType: () => states,
            retryContentInitialization: jest.fn(async () => {
                calls.push('retry');
            }),
            reloadCategories: jest.fn(async () => {
                calls.push('categories');
            }),
            reloadCachedContent: jest.fn(async () => {
                calls.push('content');
            }),
        };
        const api = {
            getCategories: jest.fn(async () => {
                calls.push('probe');
                return [];
            }),
        };
        const dataSource = {
            getPlaylist: jest.fn(async () => ({
                serverUrl: 'http://provider.example.test',
                username: 'synthetic',
                password: 'synthetic',
            })),
            clearSessionCache: jest.fn(() => calls.push('clear')),
        };
        const services = new Map<unknown, unknown>([
            [XTREAM_DATA_SOURCE, dataSource],
            [XtreamStore, store],
            [XtreamApiService, api],
        ]);
        const injector = {
            get: (token: unknown) => services.get(token),
        } as unknown as EnvironmentInjector;
        return {
            api,
            calls,
            refresh: () => refreshXtreamCatalogInBrowser(injector, 'source-1'),
            setStates: (next: typeof states) => (states = next),
            store,
        };
    }

    it('reloads the open source once the provider has answered', async () => {
        const { calls, refresh } = setup();
        await refresh();
        expect(calls).toEqual(['probe', 'clear', 'categories', 'content']);
    });

    it('keeps the lists when the provider does not answer', async () => {
        const { api, calls, refresh } = setup();
        api.getCategories.mockRejectedValueOnce(new Error('offline'));
        await expect(refresh()).rejects.toThrow('offline');
        expect(calls).toEqual([]);
    });

    it('only drops the lists of a source that is not open', async () => {
        const { calls, refresh } = setup('source-2');
        await refresh();
        expect(calls).toEqual(['probe', 'clear']);
    });

    it('retries a first load that failed, and reports a new failure', async () => {
        const { calls, refresh, store } = setup('source-1', false);
        await refresh();
        expect(calls).toEqual(['probe', 'retry']);
        store.contentInitBlockReason.mockReturnValue('error');
        await expect(refresh()).rejects.toThrow('could not be loaded');
    });

    it('reports a list that could not be read again', async () => {
        const { refresh, setStates, store } = setup();
        store.reloadCachedContent.mockImplementationOnce(async () => {
            setStates({ live: 'ready', vod: 'idle', series: 'idle' });
        });
        await expect(refresh()).rejects.toThrow('could not be loaded');
    });
});
