'use strict';
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { createArtworkCache, dimensions } = require('../art');
const { checkEncoder, encoderPath } = require('../encoder');
const { ffmpeg, tagBytes } = require('../audio');
const local = path.resolve('build/media-test/node_modules/@ffmpeg-installer/win32-x64/ffmpeg.exe');
if (!process.env.FFMPEG_PATH && fs.existsSync(local)) process.env.FFMPEG_PATH = local;
const hasEncoder = checkEncoder().jpeg;
test('thumbnails are decodable, preserve timed lyrics and leave music untouched', { skip: !hasEncoder }, async t => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'caih-pictures-'));
    t.after(() => fs.rmSync(root, {recursive:true,force:true}));
    const cover = path.join(root,'art.png');
    await ffmpeg(['-f','lavfi','-i','testsrc2=size=896x896:rate=1','-frames:v','1',cover]);
    let allow = true;
    const optimize = createArtworkCache({mode:'auto', available: () => allow});
    for (const format of ['mp3','flac','m4a','v4.mp3']) {
        const file = path.join(root, 'track.' + format);
        const lyric = '[00:01.23]Hold the light';
        await ffmpeg(['-f','lavfi','-i','sine=frequency=220:duration=1', '-i',cover, '-map','0:a','-map','1:v',
            '-c:v','copy','-disposition:v:0','attached_pic','-metadata','lyrics=' + lyric,
            ...(format === 'mp3' ? ['-id3v2_version','3'] : []),file]);
        const before = fs.readFileSync(file);
        const raw = await tagBytes(file,before.length);
        allow = false;
        assert.equal(await optimize(format, raw), raw);
        allow = true;
        const small = await optimize(format,raw);
        t.diagnostic(format + ' tags ' + raw.length + ' -> ' + small.length + ' B');
        assert.ok(small.length < raw.length && small.length > 200,format);
        assert.ok(small.includes(Buffer.from(lyric)) || small.includes(Buffer.from(lyric,'utf16le')),format + ' lyrics');
        allow = false;
        assert.equal(await optimize(format,raw), small);
        const from = small.indexOf(Buffer.from([255,216,255]));
        assert.ok(from >= 0);
        const jpeg = small.subarray(from,small.indexOf(Buffer.from([255,217]),from)+2);
        assert.ok(dimensions(jpeg)?.width <= 448);
        const result = spawnSync(encoderPath(), ['-v','error','-f','mjpeg','-i','pipe:0','-frames:v','1','-f','null','-'],
            { input:jpeg, windowsHide:true });
        assert.equal(result.status,0,result.stderr?.toString());
        assert.deepEqual(before,fs.readFileSync(file));
    }
});
test('malformed and oversize artwork falls back without spawning a decoder', async () => {
    const cache = createArtworkCache({mode:'auto',available: () => true});
    for (const prefix of ['ID3\x04\0\0\x7f\x7f\x7f\x7f','fLaC\x06\xff\xff\xff','\0\0\0\x08moov']) {
        const data = Buffer.concat([Buffer.from(prefix,'latin1'),Buffer.alloc(40000)]);
        assert.equal(await cache(prefix,data),data);
    }
});
