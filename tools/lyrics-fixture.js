'use strict';
// Usage: node tools/lyrics-fixture.js build/music-check/<silent local-music-check run>
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const { createHash } = require('node:crypto');

// Only read the generated silent MP3. No request can select another file or directory.
function sample(dir) {
    const root = path.join(fs.realpathSync(path.resolve(__dirname, '..')), 'build', 'music-check');
    const run = path.resolve(dir);
    const file = path.join(run, 'music', '01 测试音 - 午后.mp3');
    if (path.relative(root, path.dirname(run)) || path.relative(file, fs.realpathSync(file))) {
        throw new Error('Invalid fixture directory');
    }
    const stat = fs.lstatSync(file);
    if (!stat.isFile() || stat.size < 12 || stat.size > 16 * 1024 * 1024) throw new Error('Invalid track');
    const data = fs.readFileSync(file);
    // Pin the known 60-second silent sample, not a local-music-check run containing pink noise.
    if (hash(data) !== 'a563f2f6ec59e3dcea94355dfb91546e2205ddac1d16c1faf9230b1efb40358a') {
        throw new Error('Unexpected audio');
    }
    return data;
}

function hash(data) {
    return createHash('sha256').update(data).digest('hex');
}

let mp3;
try {
    if (process.argv.length !== 3) throw new Error('Missing directory');
    mp3 = sample(process.argv[2]);
} catch {
    console.error('Expected the silent test MP3 in build/music-check/<run>/music');
    process.exit(1);
}
const end = 10 + mp3.subarray(6, 10).reduce((size, b) => size * 128 + (b & 127), 0);
const tags = mp3.subarray(0, end);
const bare = mp3.subarray(end);
const etags = new Map([mp3, bare, tags].map(data => [data, '"' + hash(data) + '"']));
const names = ['00 内嵌歌词', '01 原始标签', '02 独立歌词', '03 纯文本歌词', '04 无歌词'];
const index = JSON.stringify({ code: 0, playlists: [
    { id: 'music', kind: 'server', name: 'music', owner: 'server', isPublic: true, songCount: names.length }
] });
const playlist = '<ul id="playlist">' + names.map(name =>
    `<li data-src="/music/${encodeURIComponent(name)}.mp3" data-tags="1">${name}</li>`
).join('') + '</ul>';
const files = new Map(names.map((name, i) => ['/music/' + name + '.mp3', i]));
const lyrics = new Map([
    ['/lyrics/music/' + names[2], Array.from({ length: 20 }, (_, i) =>
        `[00:${String(i * 3).padStart(2, '0')}.00]独立歌词 第 ${i + 1} 行`).join('\n')],
    ['/lyrics/music/' + names[3], '纯文本歌词\n这是第二行\n这是第三行']
]);

function audio(req, res, data) {
    const etag = etags.get(data);
    res.setHeader('Content-Type', 'audio/mpeg');
    res.setHeader('Accept-Ranges', 'bytes');
    res.setHeader('ETag', etag);
    if (req.headers['if-none-match'] === etag) return res.writeHead(304).end();
    const range = req.headers.range;
    if (range && (!req.headers['if-range'] || req.headers['if-range'] === etag)) {
        const parts = /^bytes=(\d*)-(\d*)$/.exec(range);
        const size = data.length;
        const start = parts?.[1] ? Number(parts[1]) : Math.max(0, size - Number(parts?.[2]));
        const last = parts?.[1] && parts[2] ? Math.min(Number(parts[2]), size - 1) : size - 1;
        if (!parts || start > last) return res.writeHead(416, { 'Content-Range': 'bytes */' + size }).end();
        res.statusCode = 206;
        res.setHeader('Content-Range', `bytes ${start}-${last}/${size}`);
        data = data.subarray(start, last + 1);
    }
    res.setHeader('Content-Length', data.length);
    res.end(req.method === 'HEAD' ? undefined : data);
}

function serve(port, req, res) {
    const [raw, query] = req.url.split('?', 2);
    res.once('close', () => console.log(port, req.method, raw, res.statusCode));
    if (req.method !== 'GET' && req.method !== 'HEAD') return res.writeHead(405).end();
    let route;
    try { route = decodeURIComponent(raw); }
    catch { return res.writeHead(400).end(); }
    res.setHeader('Cache-Control', 'private, no-cache');
    // Synthetic search results. The regular fixture never asks for external lyrics.
    if (route === '/cloud/sources') return res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({
        code: 0, defaultSource: 'test', sources: [{ id: 'test', catalog: 'wy', name: '测试', qualities: ['standard'] }]
    }));
    if (route === '/cloud/search' && new URLSearchParams(query).get('source') === 'test')
        return res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({
            code: 0, tracks: [{ id: 186016, name: '测试候选版本', artists: '仅用于测试', album: '测试' }]
        }));
    if (route === '/playlists') return res.writeHead(200, { 'Content-Type': 'application/json' }).end(index);
    if (port === 31421 && route.startsWith('/music-list/')) return res.writeHead(503).end();
    if (route === '/music-list/music') return res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' }).end(playlist);
    if (files.has(route)) {
        const mode = new URLSearchParams(query).get('stream');
        const embedded = files.get(route) < 2 && mode !== 'auto' && mode !== 'lite';
        return audio(req, res, embedded ? mp3 : bare);
    }
    if (route.startsWith('/tags/') && files.has(route.slice(5))) {
        const i = files.get(route.slice(5));
        if (port === 31420 && i === 1) return res.writeHead(503).end();
        const data = i < 2 ? tags : Buffer.alloc(0);
        if (data.length) res.setHeader('ETag', etags.get(data));
        return res.writeHead(200, { 'Content-Type': 'application/octet-stream', 'Content-Length': data.length }).end(data);
    }
    if (lyrics.has(route)) return res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' }).end(lyrics.get(route));
    res.writeHead(404).end();
}

for (const port of [31420, 31421]) {
    http.createServer((req, res) => serve(port, req, res)).listen(port, '127.0.0.1');
}
