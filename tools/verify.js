'use strict';
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const http = require('node:http');
const zlib = require('node:zlib');
const { once } = require('node:events');
const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const WebSocket = require('ws');

function read(port, route, encoding = 'identity') {
    return new Promise((resolve, reject) => {
        const request = http.get({ hostname: '127.0.0.1', port, path: route, agent: false,
            headers: { 'Accept-Encoding':encoding }, signal:AbortSignal.timeout(15000) }, res => {
            const chunks = [];
            res.on('data', chunk => chunks.push(chunk));
            res.on('error',reject);
            res.on('end',() => {
                try {
                    const buffer = Buffer.concat(chunks);
                    const type = res.headers['content-encoding'];
                    const body = type === 'br' ? zlib.brotliDecompressSync(buffer)
                        : type === 'gzip' ? zlib.gunzipSync(buffer) : buffer;
                    resolve({body, status:res.statusCode, bytes:buffer.length, type:type || 'identity'});
                } catch (err) { reject(err); }
            });
        });
        request.on('error',reject);
    });
}
async function verify(port, isolated = false) {
    const getJson = async route => {
        const result = await read(port,route);
        assert.equal(result.status,200,route);
        return JSON.parse(result.body);
    };
    const health = await getJson('/health');
    assert.ok(health.ok && health.service === 'caih' && health.version === 2, 'expected caih server v2');
    console.log('Health:',JSON.stringify(health));
    if (!health.encoder.aac) console.warn('WARNING: FFmpeg AAC unavailable. Original files are still playable.');
    const sources = await getJson('/cloud/sources');
    assert.ok(sources.sources.length && sources.sources.some(s => s.id === sources.defaultSource));
    console.log('Sources:',sources.sources.map(s => s.id).join(', '));
    if (isolated) assert.ok(sources.sources.some(s => s.id === 'helloworld'));
    await getJson('/playlists');
    const plain = await read(port,'/');
    assert.ok(plain.status === 200 && plain.body.includes('id="listenTogetherButton"'));
    const sizes = ['identity=' + plain.bytes];
    for (const mode of ['gzip','br']) {
        const result = await read(port,'/',mode);
        assert.deepEqual(result.body,plain.body);
        sizes.push(result.type+'='+result.bytes);
        if (isolated) assert.equal(result.type,mode);
    }
    console.log('Player HTML bytes:',sizes.join(' '));
    for (const file of ['/web/player.css','/web/cover.webp','/web/room.js','/web/cloud.js','/web/player.js','/vendor/tags.js']) {
        assert.equal((await read(port,file)).status,200,file);
    }
    for (const file of ['/server.js','/sources.local.json','/.caih-backups/index.html']) {
        assert.equal((await read(port,file)).status,404,file);
    }
    const socket = new WebSocket('ws://127.0.0.1:' + port + '/listen',{handshakeTimeout:5000});
    const timeout = setTimeout(() => socket.terminate(), 7000);
    try {
        await once(socket,'open');
        const pong = once(socket, 'message', {signal:AbortSignal.timeout(5000)});
        socket.send(JSON.stringify({type:'ping',sent:1}));
        assert.equal(JSON.parse((await pong)[0]).type,'pong');
    } finally { clearTimeout(timeout); socket.terminate(); }
    console.log('OK /health, sources, library, assets, compression, privacy, WebSocket');
}
async function smoke() {
    const root = path.join(os.tmpdir(), 'caih-smoke-' + randomUUID());
    fs.mkdirSync(root);
    process.env.MUSIC_ROOT = root;
    process.env.COMPRESSION_MODE = 'always';
    // This isolated check never reads the real library or evaluates a local provider.
    for (const key of ['MUSIC_CATALOG','LX_SOURCE_FILE','MUSIC_HOSTS']) delete process.env[key];
    const providers = require('../server/providers');
    process.env.MUSIC_SOURCES_FILE = path.join(root,'smoke.json');
    fs.writeFileSync(process.env.MUSIC_SOURCES_FILE,JSON.stringify({defaultSource:'auto',
        auto:['helloworld','gd','xingchen','qixian'], sources:Object.keys(providers.definitions).map(type => ({type}))}));
    const server = require('../server');
    try {
        server.listen(0,'127.0.0.1');
        await once(server,'listening');
        await verify(server.address().port, true);
    } finally {
        server.closeAllConnections();
        server.close();
        fs.rmSync(root,{ recursive:true, force:true, maxRetries:4 });
    }
}
if (require.main === module) {
    const port = process.argv[2] && Number(process.argv[2]);
    if (process.argv[2] && !(Number.isInteger(port) && port > 0 && port < 65536)) throw Error('Invalid local port');
    (port ? verify(port) : smoke()).catch(err => { console.error(err.message); process.exitCode = 1; });
}
module.exports = { verify, smoke };
