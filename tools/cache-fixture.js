'use strict';
// Usage: node tools/cache-fixture.js build/music-check/<local-music-check run>
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const { createHash } = require('node:crypto');

const playlists = [
    { id: 'music', kind: 'server', name: 'music', owner: 'server', isPublic: true, songCount: 2 },
    { id: 'yhDemo_public', kind: 'user', name: 'public', owner: 'Demo', isPublic: true, songCount: 2 }
];
const index = JSON.stringify({ code: 0, playlists });
const lists = new Map();
const media = new Map();

// Snapshot just these two files before listening. A URL can never select a file on disk.
function loadTracks(dir) {
    const root = path.join(fs.realpathSync(path.resolve(__dirname, '..')), 'build', 'music-check');
    const run = path.resolve(dir);
    const music = path.join(run, 'music');
    if (path.relative(root, path.dirname(run)) || path.relative(music, fs.realpathSync(music))) {
        throw new Error('Invalid fixture directory');
    }
    const names = ['01 测试音 - 午后.mp3', '02 练习曲 - 晚风.mp3'];
    const tracks = names.map((name, i) => {
        const file = path.join(music, name);
        const stat = fs.lstatSync(file);
        if (!stat.isFile() || stat.size < 3 || stat.size > 16 * 1024 * 1024) throw new Error('Invalid track');
        const data = fs.readFileSync(file);
        if (data.toString('ascii', 0, 3) !== 'ID3' && !(data[0] === 255 && (data[1] & 224) === 224)) {
            throw new Error('Expected MP3');
        }
        const etag = '"' + createHash('sha256').update(data).digest('hex') + '"';
        return { name, data, etag, chunked: i === 0 };
    });
    for (const { id } of playlists) {
        const rows = tracks.map(track => {
            media.set(`/${id}/${track.name}`, track);
            const src = `/${id}/${encodeURIComponent(track.name)}`;
            return `<li data-src="${src}" data-tags="1">${path.parse(track.name).name}</li>`;
        });
        lists.set('/music-list/' + id, '<ul id="playlist">' + rows.join('') + '</ul>');
    }
}

function audio(req, res, { data, etag, chunked }) {
    res.setHeader('Content-Type', 'audio/mpeg');
    res.setHeader('Accept-Ranges', 'bytes');
    res.setHeader('ETag', etag);
    const match = req.headers['if-none-match']?.split(',').some(s => ['*', etag, 'W/' + etag].includes(s.trim()));
    if (match) return res.writeHead(304).end();
    const range = req.headers.range;
    if (range && (!req.headers['if-range'] || req.headers['if-range'] === etag)) {
        const parts = /^bytes=(\d*)-(\d*)$/.exec(range);
        const size = data.length;
        const start = parts?.[1] ? Number(parts[1]) : Math.max(0, size - Number(parts?.[2]));
        const end = parts?.[1] && parts[2] ? Math.min(Number(parts[2]), size - 1) : size - 1;
        if (!parts || start > end) return res.writeHead(416, { 'Content-Range': 'bytes */' + size }).end();
        res.statusCode = 206;
        res.setHeader('Content-Range', `bytes ${start}-${end}/${size}`);
        data = data.subarray(start, end + 1);
    }
    if (!chunked) res.setHeader('Content-Length', data.length);
    if (req.method === 'HEAD') return res.end();
    if (!chunked) return res.end(data);
    res.setHeader('Transfer-Encoding', 'chunked');
    // Multiple writes keep this response lengthless even on a fast local connection.
    let offset = 0;
    function write() {
        while (offset < data.length) {
            const block = data.subarray(offset, offset + 32768);
            offset += block.length;
            if (!res.write(block)) return res.once('drain', write);
        }
        res.end();
    }
    write();
}

function serve(port, req, res) {
    // stream and sid select the same test representation. Never log query parameters.
    const raw = req.url.split('?', 1)[0];
    res.once('close', () => console.log(port, req.method, raw, res.statusCode));
    if (req.method !== 'GET' && req.method !== 'HEAD') return res.writeHead(405).end();
    let route;
    try { route = decodeURIComponent(raw); }
    catch { return res.writeHead(400).end(); }
    if (port === 31418 && route !== '/playlists') return res.writeHead(503).end();
    if (port === 31419 && route !== '/music-list/music') return res.writeHead(503).end();
    if (route === '/playlists') return res.writeHead(200, { 'Content-Type': 'application/json' }).end(index);
    if (lists.has(route)) return res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' }).end(lists.get(route));
    if (media.has(route)) return audio(req, res, media.get(route));
    if (route.startsWith('/tags/') && media.has(route.slice(5))) {
        const prefix = media.get(route.slice(5)).data.subarray(0, 256 * 1024);
        return res.writeHead(200, { 'Content-Type': 'application/octet-stream', 'Content-Length': prefix.length }).end(prefix);
    }
    res.writeHead(404).end();
}

try {
    if (process.argv.length !== 3) throw new Error('Missing directory');
    loadTracks(process.argv[2]);
} catch {
    console.error('Expected two test MP3s in build/music-check/<run>/music');
    process.exit(1);
}
for (const port of [31417, 31418, 31419]) {
    http.createServer((req, res) => serve(port, req, res)).listen(port, '127.0.0.1');
}
