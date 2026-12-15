'use strict';
const { test } = require('node:test');
const assert = require('node:assert/strict');
const express = require('express');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const { randomUUID } = require('node:crypto');
const { once } = require('node:events');
const { setTimeout: pause } = require('node:timers/promises');
const { installImports } = require('../imports');
test('only automatic mode retries failed sources, names the final source and keeps the selected quality', async t => {
    const app = express();
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'caih-auto-'));
    const dest = path.join(root,'music');
    fs.mkdirSync(dest);
    const ffmpeg = process.env.FFMPEG_PATH;
    process.env.FFMPEG_PATH = path.join(root,'omitted-ffmpeg');
    const calls = [], complete = Buffer.concat([Buffer.from('ID3'), Buffer.alloc(500000)]);
    function route(id, body, type) {
        return { id, async info() { return {id,name:id,qualities:['320k']}; },
            async lookup() { return {id:12,name:'完整录音',durationMs:100000}; },
            async metadata() { return {lrc:''}; },
            async open(track,quality) {
                calls.push([id,track.id,quality]);
                return new Response(body,{headers:{'content-type':type}});
            }
        };
    }
    const offline = route('offline','not available','text/html');
    const preview = route('preview',complete.subarray(0,35000),'audio/mpeg');
    const full = route('full',complete,'audio/mpeg');
    const auto = { ...offline, id:'auto', candidates: () => [offline,preview,full] };
    installImports(app, {root,maxBytes:1000000,sanitizeName: s => s,writable: () => null,
        variants:{prepare: () => {}}, sources:{get: id => id === 'auto' ? auto : preview} });
    const server = app.listen(0,'127.0.0.1');
    await once(server, 'listening');
    t.after(() => {
        if (ffmpeg === undefined) delete process.env.FFMPEG_PATH; else process.env.FFMPEG_PATH = ffmpeg;
        server.closeAllConnections();
        server.close();
        fs.rmSync(root,{recursive:true,force:true});
    });
    const url = 'http://127.0.0.1:' + server.address().port + '/cloud/jobs';
    async function submit(source,label) {
        const job = {source, user:'测试', target:'music', id:randomUUID(),quality:'320k',items:[{ id:12,label }]};
        const response = await fetch(url,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(job)});
        assert.equal((await response.json()).code,0);
        for (let i=0;i<200;i++) {
            const j = await (await fetch(url + '/' + job.id)).json();
            if (j.state === 'done') return j;
            await pause(20);
        }
        throw Error('import timed out');
    }
    const a = await submit('auto','完整录音');
    assert.equal(a.added,1);
    assert.match(a.log[0],/full/);
    assert.deepEqual(calls,[['offline',12,'320k'],['preview',12,'320k'],['full',12,'320k']]);
    assert.deepEqual(fs.readFileSync(path.join(dest,'完整录音.mp3')),complete);
    calls.length = 0;
    const b = await submit('preview','手选');
    assert.equal(b.failed,1);
    assert.match(b.log[0],/片段/);
    assert.deepEqual(calls,[['preview',12,'320k']]);
    assert.deepEqual(fs.readdirSync(dest),['完整录音.mp3']);
});
