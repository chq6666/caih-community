'use strict';
// Isolated loopback fixture. No personal libraries, external music providers or live rooms involved.
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const { once } = require('node:events');
const { ffmpeg } = require('../server/audio');
const { randomUUID } = require('node:crypto');
const root = path.join(__dirname, '..', 'build', 'music-check', randomUUID());
const music = path.join(root, 'music');
fs.mkdirSync(music, { recursive: true });
const binary = path.resolve('build/media-test/node_modules/@ffmpeg-installer/win32-x64/ffmpeg.exe');
if (!process.env.FFMPEG_PATH && fs.existsSync(binary)) process.env.FFMPEG_PATH = binary;
async function start() {
    const file = path.join(music, '01 测试音 - 午后.mp3');
    const lyrics = Array.from({ length: 20 }, (_, i) =>
        '[00:' + String(i * 3).padStart(2, '0') + '.00]第 ' + (i + 1) + ' 行 · 同步测试').join('\n');
    await ffmpeg(['-f', 'lavfi', '-i', 'anoisesrc=color=pink:duration=60:sample_rate=44100', '-af',
        process.env.CAIH_TEST_SILENT === '1' ? 'volume=0' : 'volume=-36dB',
        '-metadata', 'lyrics=' + lyrics, '-b:a', '256k', file]);
    await ffmpeg(['-i', file, '-i', path.resolve('artwork/launcher.png'), '-map', '0:a', '-map', '1:v',
        '-c', 'copy', '-id3v2_version', '3', '-disposition:v:0', 'attached_pic',
        path.join(music, '02 练习曲 - 晚风.mp3')]);
    const origin = http.createServer((req, res) => {
        res.setHeader('Content-Type', 'audio/mpeg');
        fs.createReadStream(file).pipe(res);
    });
    origin.listen(0, '127.0.0.1');
    await once(origin, 'listening');
    process.env.MUSIC_HOSTS = '127.0.0.1:' + origin.address().port;
    process.env.MUSIC_ROOT = root;
    process.env.AUDIO_KBPS ||= '320';
    process.env.MUSIC_CATALOG = path.join(root, 'catalog.json');
    const url = 'http://' + process.env.MUSIC_HOSTS + '/track.mp3';
    const tracks = ['初夏', '星辰', '海岸', '山风', '清晨', '暮色'].map((name, i) =>
        ({ id: 200 + i, name, artists: '测试乐队', album: '云端试听', urls: { standard: url }, lyrics }));
    fs.writeFileSync(process.env.MUSIC_CATALOG, JSON.stringify({ name: '云端测试曲库', tracks }));
    fs.writeFileSync(path.join(root, 'other.json'), JSON.stringify({ name: '备用测试源',
        tracks: [{ id: 200, name: '晚霞', artists: '备用乐队', urls: { '128k': url, '320k': url }, lyrics }] }));
    process.env.MUSIC_SOURCES_FILE = path.join(root, 'sources.json');
    fs.writeFileSync(process.env.MUSIC_SOURCES_FILE, JSON.stringify({ defaultSource: 'first', sources: [
        { id: 'first', type: 'catalog', file: 'catalog.json' }, { id: 'second', type: 'catalog', file: 'other.json' }
    ] }));
    const server = require('../server');
    server.on('request', (req, res) => {
        res.on('close', () => console.log(req.method, req.url.split('?')[0], res.statusCode,
            res.getHeader('X-Audio-Mode') || '', res.getHeader('Content-Length') || ''));
    });
    server.listen(Number(process.env.PORT || 31415), '127.0.0.1');
    await once(server, 'listening');
    console.log('Local test server on ' + server.address().port, root);
}
start().catch(e => { console.error(e); process.exitCode = 1; });
