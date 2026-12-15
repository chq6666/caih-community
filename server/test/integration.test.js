'use strict';
const { test } = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const { once } = require('node:events');
const { randomUUID } = require('node:crypto');
const { setTimeout: pause } = require('node:timers/promises');
const { spawnSync } = require('node:child_process');
const { ffmpeg } = require('../audio');
const binary = path.resolve('build/media-test/node_modules/@ffmpeg-installer/win32-x64/ffmpeg.exe');
if (!process.env.FFMPEG_PATH && fs.existsSync(binary)) process.env.FFMPEG_PATH = binary;
const hasEncoder = spawnSync(process.env.FFMPEG_PATH || 'ffmpeg', ['-version'], { windowsHide: true }).status === 0;

test('cloud + streaming over real sockets', { timeout: 60000 }, async t => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'caih-test-'));
    process.env.MUSIC_ROOT = root;
    process.env.MUSIC_CATALOG = path.join(root, 'catalog.json');
    const tone = path.join(root, 'test.mp3');
    if (hasEncoder) await ffmpeg(['-f', 'lavfi', '-i', 'sine=frequency=440:duration=6', '-b:a', '256k', tone]);
    else fs.writeFileSync(tone, Buffer.concat([Buffer.from('ID3'), Buffer.alloc(16000)]));
    const sample = fs.readFileSync(tone);
    let hits = 0;
    const origin = http.createServer((req, res) => {
        if (req.url === '/redirect') return res.writeHead(302, { Location: 'https://unlisted.example/song' }).end();
        if (req.url === '/bad') return res.end('<html>no file</html>');
        if (req.url === '/stalled') { res.write(sample.subarray(0, 1024)); return; }
        if (req.url === '/broken') { res.writeHead(200, { 'Content-Length': sample.length + 512 }); res.write(sample); res.destroy(); return; }
        hits++;
        res.setHeader('Content-Type', 'audio/mpeg');
        res.end(sample);
    });
    origin.listen(0, '127.0.0.1');
    await once(origin, 'listening');
    process.env.MUSIC_HOSTS = '127.0.0.1:' + origin.address().port;
    const tracks = ['tone', 'bad', 'redirect', 'broken', 'stalled'].map((p, i) => ({
        name: '合成音 ' + p, id: i + 1, artists: '测试', lyrics: '[00:00.00]Hello world',
        urls: { standard: 'http://' + process.env.MUSIC_HOSTS + '/' + p }
    }));
    fs.writeFileSync(process.env.MUSIC_CATALOG, JSON.stringify({ name: '本地测试源', tracks }));
    process.env.MUSIC_SOURCES_FILE = path.join(root, 'sources.test.json');
    fs.writeFileSync(path.join(root, 'second.json'), JSON.stringify({ name:'第二音源', tracks: [
        { id: 1, name:'第二音源的新歌', urls: { '320k': tracks[0].urls.standard } },
        { id: 2, name:'只给试听', durationMs: 240000, urls: { '320k': tracks[0].urls.standard } },
        { id: 3, name:'时长异常', durationMs: 25000, urls: { '320k': tracks[0].urls.standard } }
    ] }));
    fs.writeFileSync(process.env.MUSIC_SOURCES_FILE, JSON.stringify({ sources: [
        { id:'first', type:'catalog', file:'catalog.json' }, { id:'second', type:'catalog', file:'second.json' }
    ] }));
    const server = require('../../server');
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    t.after(async () => {
        server.closeAllConnections();
        server.close();
        origin.closeAllConnections();
        origin.close();
        await fs.promises.rm(root, { recursive: true, force: true, maxRetries: 5 });
    });
    const url = 'http://127.0.0.1:' + server.address().port;
    const get = (uri, opt) => fetch(url + uri, opt);
    const json = async (uri, obj) => (await get(uri, obj && { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(obj) })).json();
    const job = { id: randomUUID(), user: '张三', quality: 'standard', target: 'music',
        items: [{ id: 1, label: '曲子 & 100% #1' }, { id: 1, label: '曲子 & 100% #1' },
            ...[2, 3, 4].map(id => ({ id, label: '失败' + id }))] };
    const done = async (id, state = 'done') => {
        for (let i = 0; i < 300; i++) {
            const progress = await json('/cloud/jobs/' + id);
            if (progress.state === state) return progress;
            await pause(50);
        }
        throw Error('任务超时');
    };

    await t.test('no client script required, no source URLs leaked, no duplicate downloads', async () => {
        assert.equal((await json('/cloud/source')).name, '本地测试源');
        const list = await json('/cloud/search?q=tone');
        assert.equal(list.tracks[0].id, 1);
        assert.equal(list.tracks[0].urls, undefined);
        assert.equal((await get('/catalog.json')).status, 404);
        assert.equal((await get('/server.js')).status, 404);
        assert.equal((await get('/server/sources.js')).status, 404);
        assert.equal((await get('/vendor/tags.js')).status, 200);
        assert.equal((await json('/cloud/jobs', job)).code, 0);
        assert.equal((await json('/cloud/jobs', job)).id, job.id);
        const result = await done(job.id);
        assert.equal(result.added, 1, JSON.stringify(result));
        assert.equal(result.skipped, 1);
        assert.equal(result.failed, 3);
        assert.equal(hits, 1);
        assert.equal((await json('/cloud/jobs/' + job.id + '?after=4')).log.length, 1);
        assert.deepEqual(fs.readdirSync(path.join(root, 'music')), ['曲子 & 100% #1.mp3']);
    });
    await t.test('source ids are pinned to jobs, invalid quality and preview clips do not publish', async () => {
        const listing = await json('/cloud/sources');
        assert.deepEqual(listing.sources.map(s => s.id), ['first', 'second']);
        assert.equal((await json('/cloud/source?source=second')).name, '第二音源');
        assert.equal((await json('/cloud/search?q=tone&source=second')).tracks.length, 0);
        assert.equal((await json('/cloud/search?q=tone&source=missing')).code, 1);
        const other = { ...job, source: 'second', id: randomUUID(), items: [
            { id: 1, label: '二号曲库' }, { id: 2, label: '试听片段' }
        ] };
        if (hasEncoder) other.items.push({ id:3, label: '时长异常' });
        assert.equal((await json('/cloud/jobs', other)).code, 1);
        other.quality = '320k';
        assert.equal((await json('/cloud/jobs', other)).source, 'second');
        assert.equal((await json('/cloud/jobs', { ...other, source:'first', quality:'standard' })).code, 1);
        const result = await done(other.id);
        assert.equal(result.added, 1);
        assert.equal(result.failed, hasEncoder ? 2 : 1, JSON.stringify(result));
        assert.match(result.log[0], /第二音源/);
        assert.match(result.log[1], /片段/);
        assert.equal(fs.readdirSync(path.join(root, 'music')).some(s => s.startsWith('.import-') || s.includes('时长异常')), false);
    });
    const file = '/music/' + encodeURIComponent('曲子 & 100% #1.mp3');
    await t.test('encoded names, compact tags, byte seeking, resume validation and HEAD', async t => {
        const html = await (await get('/music-list/music')).text();
        assert.ok(html.includes(file) && html.includes('&amp;'));
        const full = Buffer.from(await (await get(file)).arrayBuffer());
        const part = await get(file, { headers: { Range: 'bytes=12-87' } });
        const etag = part.headers.get('etag');
        assert.equal(part.status, 206);
        assert.equal(part.headers.get('content-range'), 'bytes 12-87/' + full.length);
        assert.deepEqual(Buffer.from(await part.arrayBuffer()), full.subarray(12, 88));
        assert.equal((await get(file, { headers: { Range: 'bytes=9999999-' } })).status, 416);
        assert.equal((await get(file, { headers: { Range: 'bytes=-12', 'If-Range': etag } })).status, 206);
        assert.equal((await get(file, { headers: { Range: 'bytes=-12', 'If-Range': '"old"' } })).status, 200);
        assert.equal((await get(file, { method: 'HEAD' })).headers.get('content-length'), String(full.length));
        const tags = Buffer.from(await (await get('/tags' + file)).arrayBuffer());
        t.diagnostic('original ' + full.length + ' bytes, tag payload ' + tags.length + ' bytes');
        assert.ok(tags.length < full.length);
        if (hasEncoder) assert.ok(tags.includes(Buffer.from('Hello world')));
    });
    await t.test('smaller cached AAC version stays stable across seek', { skip: !hasEncoder }, async t => {
        await pause(500);
        const target = file + '?stream=lite&sid=client-abcdefgh';
        const result = await get(target);
        assert.equal(result.headers.get('x-audio-mode'), 'lite');
        const small = Buffer.from(await result.arrayBuffer());
        t.diagnostic('original ' + sample.length + ', lite ' + small.length + ' bytes');
        assert.ok(small.length < sample.length * 0.55);
        assert.ok(small.indexOf('moov') < small.indexOf('mdat'));
        const range = await get(target, { headers: { Range: 'bytes=-120' } });
        assert.deepEqual(Buffer.from(await range.arrayBuffer()), small.subarray(-120));
    });
    await t.test('private checks cover jobs, tags, original and derived streams', async () => {
        const own = await json('/create-playlist?user=Alice&name=mine&pub=0', {});
        assert.equal((await json('/cloud/jobs', { ...job, id: randomUUID(), target: own.id })).code, 1);
        const raw = await get('/upload?target=' + own.id + '&user=Alice&name=x&ext=mp3', { method: 'POST', body: sample });
        assert.equal((await raw.json()).code, 0);
        for (const uri of ['/' + own.id + '/x.mp3', '/tags/' + own.id + '/x.mp3', '/' + own.id + '/x.mp3?stream=lite&sid=client-1234']) {
            assert.equal((await get(uri)).status, 404);
        }
        assert.equal((await get('/' + own.id + '/x.mp3?u=Alice')).status, 200);
    });
    await t.test('cancel in flight, no partial files', async () => {
        const before = fs.readdirSync(path.join(root, 'music')).sort();
        const id = randomUUID();
        await json('/cloud/jobs', { ...job, id, items: [{ id: 5, label: '等待取消' }] });
        await pause(80);
        await json('/cloud/jobs/' + id + '/cancel', {});
        assert.equal((await done(id, 'cancelled')).added, 0);
        assert.deepEqual(fs.readdirSync(path.join(root, 'music')).sort(), before);
    });
});
