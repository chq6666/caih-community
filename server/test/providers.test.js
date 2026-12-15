'use strict';
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const { createSources, createSource, shortPlaylistId } = require('../sources');
const { definitions, resolve } = require('../providers');

test('server-native routes only transmit a public track number and quality', async () => {
    const routes = new Set();
    for (const [type, info] of Object.entries(definitions)) {
        for (const q of info.qualities) {
            const address = await resolve(type, 8675309, q, async raw => {
                const url = new URL(raw);
                assert.equal(url.protocol, 'https:');
                assert.equal(url.hostname, info.host);
                assert.match(url.search, /8675309/);
                const media = 'https://m.music.126.net/test.mp3';
                if (type === 'helloworld') return { code: 200, url: media };
                if (type === 'suyin') return { code: 0, data: { items: [{ url: media }] } };
                return { url: media };
            });
            assert.ok(address?.startsWith('https:'), type);
            routes.add(info.host);
        }
        assert.equal(await resolve(type, 'bad', info.qualities[0]), null);
        assert.equal(await resolve(type, 1, 'bogus'), null);
    }
    assert.equal(routes.size, 8);
    assert.equal(await resolve('constructor', 1, '128k'), null);
});

test('configuration separates catalog ids, unknown routes and same-quality fallback', async t => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'caih-catalog-'));
    const previous = process.env.MUSIC_SOURCES_FILE;
    const file = process.env.MUSIC_SOURCES_FILE = path.join(root, 'registry.json');
    t.after(() => {
        if (previous) process.env.MUSIC_SOURCES_FILE = previous; else delete process.env.MUSIC_SOURCES_FILE;
        fs.rmSync(root, { recursive:true, force:true });
    });
    const put = config => fs.writeFileSync(file, JSON.stringify(config));
    const track = { id: 12, artists: '测试', urls: { standard: 'https://media.example.org/demo.mp3' } };
    for (const n of ['a', 'b']) fs.writeFileSync(path.join(root, n + '.json'),
        JSON.stringify({ name: n, tracks: [{ ...track, name: n }] }));
    const definitions = ['a', 'b'].map(id => ({ type:'catalog', id, file: id + '.json' }));
    put({ defaultSource:'b', sources:definitions });
    const registry = createSources();
    assert.equal((await registry.list()).sources[0].id, 'b');
    assert.equal((await registry.get().lookup(12)).name, 'b');
    assert.equal((await registry.get('a').lookup(12)).name, 'a');
    assert.throws(() => registry.get('../b'));
    assert.throws(() => registry.get(['b']));
    assert.equal(JSON.stringify(await registry.list()).includes('media.example.org'), false);
    put({ auto:['a','b'], sources: definitions });
    assert.throws(createSources);
    put({ sources: [definitions[0], definitions[0]] });
    assert.throws(createSources);
    const auto = ['helloworld', 'xingchen', 'gd', 'qixian'];
    put({ sources: auto.map(type => ({ type })), auto, defaultSource:'auto' });
    const choice = createSources().get();
    assert.deepEqual(choice.candidates('flac24bit').map(item=>item.id), ['helloworld', 'gd']);
    assert.deepEqual(choice.candidates('320k').map(item=>item.id), ['helloworld', 'xingchen', 'gd']);
    assert.equal(choice.candidates('bogus').length, 0);
});

test('short links and provider results cannot redirect outside the configured music hosts', async t => {
    const destinations = [];
    t.mock.method(globalThis, 'fetch', async raw => {
        const url = new URL(raw);
        destinations.push(url.host);
        if (url.host === '163cn.tv') return Response.redirect(url.pathname === '/ok' ?
            'https://music.163.com/playlist?id=76543' : 'https://bad.example.org/playlist?id=99');
        return Response.json({ code: 200, url: 'http://bad.example.org/media' });
    });
    assert.equal(await shortPlaylistId('ok'), '76543');
    await assert.rejects(shortPlaylistId('bad'));
    await assert.rejects(shortPlaylistId('../file'));
    await assert.rejects(createSource({type: 'helloworld', hosts:[]}).open({id:42}, '320k', AbortSignal.timeout(3000)));
    assert.deepEqual(destinations, ['163cn.tv','163cn.tv','mcp.nianxinxz.com']);
});
