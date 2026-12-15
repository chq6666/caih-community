'use strict';
const { spawn } = require('node:child_process');
const { encoderPath } = require('./encoder');

// Rewrite *only* the picture block in the small tag response. Keep the source
// file, all synchronized lyrics, alternate text encodings and playback bytes intact.
const maxSide = 448;
const threshold = 32 * 1024;
function dimensions(data) {
    if (data.length >= 24 && data.readUInt32BE() === 0x89504e47 && data.toString('ascii', 12, 16) === 'IHDR')
        return { width: data.readUInt32BE(16), height: data.readUInt32BE(20), input: 'png_pipe' };
    if (data.length < 12 || data.readUInt16BE() !== 0xffd8) return null;
    for (let p = 2; p + 9 <= data.length && data[p] === 255;) {
        const marker = data[p+1];
        if (marker === 255) { p++; continue; }
        const n = data.readUInt16BE(p+2);
        if (n < 2 || p+2+n > data.length) break;
        if ([192,193,194].includes(marker) && n >= 7)
            return { width: data.readUInt16BE(p+7), height: data.readUInt16BE(p+5), input: 'mjpeg' };
        p += n+2;
    }
    return null;
}
function shrink(picture) {
    const size = dimensions(picture);
    if (!size || !size.width || !size.height || size.width > 8192 || size.height > 8192 ||
        size.width * size.height > 16777216 || picture.length < threshold) return null;
    const factor = Math.min(1, maxSide / Math.max(size.width, size.height));
    const w = Math.max(1, Math.round(factor * size.width));
    const h = Math.max(1, Math.round(factor * size.height));
    return new Promise(resolve => {
        const child = spawn(encoderPath(process.env.MUSIC_ROOT), [
            '-v', 'error', '-nostdin', '-protocol_whitelist', 'pipe', '-threads', '1',
            '-f', size.input, '-i', 'pipe:0', '-frames:v', '1', '-filter_threads', '1',
            '-vf', 'scale=' + w + ':' + h, '-c:v', 'mjpeg', '-q:v', '6',
            '-threads', '1', '-f', 'image2pipe', 'pipe:1'
        ], { windowsHide: true, timeout: 5000, stdio: ['pipe','pipe','ignore'] });
        const chunks = [];
        let count = 0;
        child.on('error', () => resolve(null));
        child.stdin.on('error', () => {});
        child.stdout.on('data', chunk => {
            count += chunk.length;
            if (count < picture.length && count < 128 * 1024) chunks.push(chunk);
            else child.kill();
        });
        child.on('close', status => {
            const data = Buffer.concat(chunks);
            resolve(!status && count === data.length && dimensions(data)?.input === 'mjpeg' ? data : null);
        });
        child.stdin.end(picture);
    });
}
const synchsafe = (b, off) => ((b[off] & 127) << 21) | ((b[off+1] & 127) << 14) |
    ((b[off+2] & 127) << 7) | (b[off+3] & 127);
function length(n, sync = false) {
    const out = Buffer.alloc(4);
    if (sync) for (let i = 3; i >= 0; i--, n >>= 7) out[i] = n & 127;
    else out.writeUInt32BE(n);
    return out;
}
async function id3(data) {
    const version = data[3], end = 10 + synchsafe(data, 6);
    if (data[5] !== 0 || (version !== 3 && version !== 4) || end > data.length) return null;
    for (let p = 10; p + 10 <= end; ) {
        const n = version === 4 ? synchsafe(data, p+4) : data.readUInt32BE(p+4);
        const next = p+10+n;
        if (!n || next > end) break;
        if (data.toString('ascii', p, p+4) === 'APIC' && data[p+9] === 0 && n > threshold) {
            const encoding = data[p+10];
            const mimeEnd = data.indexOf(0, p+11);
            if (encoding > 3 || mimeEnd < p+11 || mimeEnd > p+60) return null;
            const unit = encoding === 1 || encoding === 2 ? 2 : 1;
            let at = mimeEnd + 2;
            while (at + unit <= next && data.readUIntBE(at,unit) !== 0) at += unit;
            const small = await shrink(data.subarray(at + unit, next));
            if (!small) return null;
            const payload = Buffer.concat([Buffer.from('\0image/jpeg\0', 'ascii'), Buffer.from([data[mimeEnd+1],0]), small]);
            const body = Buffer.concat([data.subarray(10, p+4), length(payload.length, version === 4),
                data.subarray(p+8,p+10), payload, data.subarray(next, end)]);
            return Buffer.concat([data.subarray(0,6), length(body.length, true), body]);
        }
        p = next;
    }
}
async function flac(data) {
    for (let p = 4; p+4 <= data.length;) {
        const n = data.readUIntBE(p+1, 3);
        const next = p+4+n;
        if (next > data.length) break;
        if ((data[p] & 127) === 6 && n > threshold) {
            const desc = p+12+data.readUInt32BE(p+8);
            if (desc+4 > next) break;
            const at = desc+24+data.readUInt32BE(desc);
            if (at > next || data.readUInt32BE(at-4) !== next-at) break;
            const small = await shrink(data.subarray(at, next));
            if (!small) return null;
            const {width,height} = dimensions(small);
            const payload = Buffer.concat([data.subarray(p+4, p+8), length(10), Buffer.from('image/jpeg'), length(0),
                length(width),length(height),length(24),length(0),length(small.length),small]);
            return Buffer.concat([data.subarray(0,p+1),length(payload.length).subarray(1),payload,data.subarray(next)]);
        }
        if (data[p] & 128) break;
        p = next;
    }
}
async function mp4(data, start = 0, end = data.length, depth = 0) {
    if (depth > 6) return null;
    for (let p = start; p+8 <= end;) {
        const n = data.readUInt32BE(p);
        if (n < 8 || p+n > end) break;
        const key = data.toString('ascii',p+4,p+8);
        if (key === 'covr' && n > threshold && data.toString('ascii', p+12,p+16) === 'data' &&
            data.readUInt32BE(p+8) === n-8) {
            const small = await shrink(data.subarray(p+24,p+n));
            if (!small) return null;
            return Buffer.concat([data.subarray(start,p), length(24+small.length), Buffer.from('covr'),
                length(16+small.length), Buffer.from('data'), length(13), length(0), small, data.subarray(p+n,end)]);
        }
        if (['moov','udta','meta','ilst'].includes(key)) {
            const from = p+(key === 'meta' ? 12 : 8);
            const child = await mp4(data, from, p+n, depth+1);
            if (child) return Buffer.concat([data.subarray(start,p), length(from-p+child.length),
                data.subarray(p+4,from), child, data.subarray(p+n,end)]);
        }
        p += n;
    }
}
function createArtworkCache(capacity) {
    const memory = new Map(), pending = new Map();
    let used = 0;
    return async function optimize(id, data) {
        if (data.length < threshold || capacity.mode === 'off') return data;
        if (memory.has(id)) return memory.get(id) || data;
        if (pending.has(id)) return (await pending.get(id)) || data;
        if (pending.size || !capacity.available()) return data;
        const format = data.toString('ascii', 0, 4);
        const task = (format.startsWith('ID3') ? id3(data) : format === 'fLaC' ? flac(data) : mp4(data)).catch(() => null);
        pending.set(id, task);
        const result = await task;
        pending.delete(id);
        const reduced = result && result.length < data.length ? result : null;
        memory.set(id, reduced);
        used += reduced?.length || 0;
        while (used > 16 * 1024 * 1024 || memory.size > 512) {
            const key = memory.keys().next().value;
            used -= memory.get(key)?.length || 0;
            memory.delete(key);
        }
        return reduced || data;
    };
}
module.exports = { createArtworkCache, dimensions };
