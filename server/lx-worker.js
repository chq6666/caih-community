'use strict';
// Only server administrators can supply this file. Workers isolate the event loop, not permissions.
// Never run user uploads here. Use a dedicated unprivileged service account for trusted plugins.
const { parentPort, workerData } = require('node:worker_threads');
const handlers = {};
globalThis.window = globalThis;
globalThis.lx = {
    env: 'desktop', version: '2.0.3',
    EVENT_NAMES: { request: 'request', inited: 'inited', updateAlert: 'updateAlert' },
    on(name, handler) { handlers[name] = handler; },
    send(name, details) {
        if (name === 'inited') parentPort.postMessage({ qualities: details?.sources?.wy?.qualitys || [] });
    },
    request(url, options, callback) {
        const { method = 'GET', headers = {}, body, timeout = 15000 } = options || {};
        const ctrl = new AbortController();
        const timer = setTimeout(() => ctrl.abort(), Math.min(30000, timeout));
        const data = typeof body === 'object' ? JSON.stringify(body) : body;
        fetch(url, { method, headers, body: method === 'GET' ? undefined : data, signal: ctrl.signal })
            .then(async response => {
                let value = await response.text();
                try { value = JSON.parse(value); } catch {}
                callback(null, { statusCode: response.status, headers: Object.fromEntries(response.headers), body: value });
            }).catch(error => callback(error)).finally(() => clearTimeout(timer));
        return () => ctrl.abort();
    },
    utils: {}
};
parentPort.on('message', async ({ id, track, quality }) => {
    try {
        const musicInfo = { songmid: track.id, id: track.id, name: track.name,
            artist: track.artists, singer: track.artists, albumName: track.album };
        const url = await handlers.request({ action: 'musicUrl', source: 'wy', info: { type: quality, musicInfo } });
        parentPort.postMessage({ id, url: String(url) });
    } catch { parentPort.postMessage({ id, error: true }); }
});
require(workerData);
