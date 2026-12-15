'use strict';
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { once } = require('node:events');
const http = require('node:http');
const express = require('express');
const path = require('node:path');
const fs = require('node:fs');
const os = require('node:os');
const zlib = require('node:zlib');
const { createCapacity, installTextCompression, chooseBitrate } = require('../capacity');
const { createVariants, Bandwidth } = require('../audio');
const { pipeline } = require('node:stream/promises');

test('CPU threshold pauses encoding and resumes only below the hysteresis window', () => {
    let at = 0, idle = 0;
    const gate = createCapacity({ mode:'auto', limit:75, clock: () => at, read: () => ({idle, total:at}) });
    const sample = percent => { at += 1000; idle += 10 * (100-percent); return gate.available(); };
    assert.equal(sample(35), true);
    assert.equal(sample(75), false);
    assert.equal(sample(73), false);
    assert.equal(sample(67), false);
    assert.equal(sample(66), true);
    assert.equal(sample(73), true);
    assert.equal(createCapacity({mode:'off'}).available(), false);
    assert.equal(createCapacity({mode:'always'}).available(), true);
});

test('busy CPU serves existing cache entries but does not enqueue new work', async t => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'caih-capacity-'));
    t.after(() => fs.rmSync(root, {recursive:true,force:true}));
    const gate = { mode:'auto', available: () => false };
    const v = createVariants(root, gate);
    const file = path.join(root,'file.mp3');
    fs.writeFileSync(file, 'original');
    const stat = fs.statSync(file);
    assert.equal(await v.prepare(file, stat), null);
    assert.equal(v.pending(), 0);
    const key = require('node:crypto').createHash('sha256').update(file + ':' +
        require('../audio').version(stat) + ':' + v.kbps).digest('hex').slice(0, 32);
    const cache = path.join(root, '.caih-audio');
    fs.mkdirSync(cache);
    const cached = path.join(cache, key + '.m4a');
    fs.writeFileSync(cached, 'cached');
    assert.equal(await v.prepare(file, stat, 112), cached);
    assert.equal(await v.prepare(file, stat), cached);
    assert.equal(v.pending(), 0);
    assert.equal(await createVariants(root, {mode:'off'}).prepare(file, stat), null);
});
test('bandwidth rungs reserve room for metadata and stop at a playable minimum', () => {
    assert.equal(chooseBitrate({mode:'auto', active:1, budget:0}), 112);
    assert.equal(chooseBitrate({mode:'lite', active:1, budget:0}), 80);
    assert.equal(chooseBitrate({mode:'auto', active:2, budget:240}), 80);
    assert.equal(chooseBitrate({mode:'auto', active:2, budget:176}), 64);
    assert.equal(chooseBitrate({mode:'lite', active:3, budget:160}), 48);
});

test('large tags cannot monopolize or stall an audio stream at the same total budget', async () => {
    const budget = new Bandwidth(512);
    let a = 0, b = 0, whenAudioDone;
    const copy = (background, update) => pipeline([Buffer.alloc(23040)],
        (src, ctx) => budget.limit(src, ctx, background),
        async data => { for await (const chunk of data) update(chunk.length); });
    await Promise.all([copy(false, n => { a += n; if (a === 23040) whenAudioDone = b; }), copy(true, n => { b += n; })]);
    assert.equal(a,b);
    assert.ok(whenAudioDone > 0 && whenAudioDone < a * 0.6, String(whenAudioDone));
});

test('Brotli and gzip round trip, while busy CPUs and byte ranges stay identity', async t => {
    let free = true;
    const app = express();
    installTextCompression(app, {available: () => free});
    const text = Buffer.from('暮色 · 音乐列表 1234567890\n'.repeat(800));
    app.get('/library', (req,res) => res.type('text').send(text));
    const server = app.listen(0, '127.0.0.1');
    await once(server, 'listening');
    t.after(() => server.close());
    const request = (encoding, extra = {}) => new Promise((resolve, reject) => {
        http.get({ host:'127.0.0.1', port:server.address().port, path:'/library',
            headers:{ 'accept-encoding': encoding, ...extra } }, res => {
            const chunks = [];
            res.on('data', c => chunks.push(c));
            res.on('end', () => resolve({ body: Buffer.concat(chunks), headers:res.headers }));
        }).on('error', reject);
    });
    const br = await request('br'), gzip = await request('gzip');
    assert.equal(br.headers['content-encoding'], 'br');
    assert.equal(gzip.headers['content-encoding'], 'gzip');
    assert.deepEqual(zlib.brotliDecompressSync(br.body), text);
    assert.deepEqual(zlib.gunzipSync(gzip.body), text);
    assert.ok(gzip.body.length < text.length/3);
    assert.deepEqual((await request('gzip', {range:'bytes=0-100'})).body, text);
    free = false;
    assert.deepEqual((await request('gzip')).body, text);
    t.diagnostic('test playlist ' + text.length + ' B / gzip ' + gzip.body.length + ' B / br ' + br.body.length + ' B');
});
