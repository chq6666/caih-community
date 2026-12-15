'use strict';
const fs = require('node:fs');
const path = require('node:path');
const { spawn } = require('node:child_process');
const { createHash, randomUUID } = require('node:crypto');
const { pipeline } = require('node:stream/promises');
const { performance } = require('node:perf_hooks');
const { createCapacity, chooseBitrate } = require('./capacity');
const { createArtworkCache } = require('./art');
const { encoderPath } = require('./encoder');

const MIME = { '.mp3': 'audio/mpeg', '.m4a': 'audio/mp4', '.flac': 'audio/flac' };
const MAX_TAGS = 1024 * 1024;
const version = stat => [stat.size, stat.mtimeMs, stat.ctimeMs, stat.ino].join('-');

function publish(tmp, dest) {
    try { fs.linkSync(tmp, dest); }
    catch (e) {
        // On volumes without hard links, keep the last existence check and rename in one event-loop turn.
        if (!['EPERM', 'ENOTSUP', 'EOPNOTSUPP'].includes(e.code) || fs.existsSync(dest)) throw e;
        fs.renameSync(tmp, dest);
    }
}

function ffmpeg(args, signal, measure = false) {
    return new Promise((resolve, reject) => {
        const child = spawn(encoderPath(process.env.MUSIC_ROOT),
            ['-nostdin', '-v', 'error', '-y', ...(measure ? ['-progress', 'pipe:1', '-nostats'] : []), ...args],
            { stdio: ['ignore', measure ? 'pipe' : 'ignore', 'ignore'], windowsHide: true, signal });
        // Some Node versions keep the built-in timeout alive on ENOENT.
        const timeout = setTimeout(() => child.kill(), 120000);
        timeout.unref();
        let progress = '';
        if (measure) child.stdout.on('data', buffer => { progress = (progress + buffer).slice(-4096); });
        child.once('error', error => { clearTimeout(timeout); reject(error); });
        child.once('close', code => {
            clearTimeout(timeout);
            if (code !== 0) return reject(new Error('音频处理失败'));
            const last = Array.from(progress.matchAll(/out_time_ms=(\d+)/g)).at(-1);
            // FFmpeg historically names this field out_time_ms but reports microseconds.
            resolve(last ? Math.round(Number(last[1]) / 1000) : 0);
        });
    });
}

// One conversion at a time. Files become visible only after faststart and a successful close.
function createVariants(root, capacity = createCapacity()) {
    const kbps = Math.round(Math.max(48, Math.min(160, Number(process.env.LITE_KBPS) || 80)));
    const standard = Math.round(Math.max(kbps, Math.min(192, Number(process.env.AUTO_KBPS) || 112)));
    const dir = path.join(root, '.caih-audio');
    const maxBytes = Math.max(32, Number(process.env.CACHE_MB) || 2048) * 1024 * 1024;
    const tasks = new Map();
    const failed = new Map();
    const optimize = createArtworkCache(capacity);
    const budget = Math.max(0, Number(process.env.AUDIO_KBPS) || 0);
    const defaultRate = mode => chooseBitrate({ mode, active: 2, budget, standard, lite: kbps });
    let next = Promise.resolve();
    async function prune(keep) {
        const files = [];
        let total = 0;
        for (const name of await fs.promises.readdir(dir)) {
            if (!/^[a-f0-9]{32}\.m4a$/.test(name)) continue;
            const file = path.join(dir, name);
            const stat = await fs.promises.stat(file).catch(() => null);
            if (stat) { files.push({ file, stat }); total += stat.size; }
        }
        for (const { file, stat } of files.sort((a, b) => a.stat.atimeMs - b.stat.atimeMs)) {
            if (total <= maxBytes) break;
            if (file === keep || Date.now() - stat.atimeMs < 3600000) continue;
            await fs.promises.unlink(file).catch(() => {});
            total -= stat.size;
        }
    }
    function hash(file, stat, rate) {
        return createHash('sha256').update(file + ':' + version(stat) + ':' + rate).digest('hex').slice(0, 32);
    }
    function cached(file, stat, rate) {
        const target = path.join(dir, hash(file, stat, rate) + '.m4a');
        return fs.existsSync(target) ? target : null;
    }
    function nearest(file, stat, rate, ceiling = Infinity) {
        if (capacity.mode === 'off') return null;
        const rates = [...new Set([rate, kbps, standard, 80, 64, 48])].sort((a, b) => Math.abs(a-rate) - Math.abs(b-rate));
        for (const candidate of rates) {
            if (candidate > ceiling) continue;
            const target = cached(file, stat, candidate);
            if (target) return target;
        }
        return null;
    }
    function prepare(file, stat, rate = defaultRate('auto')) {
        if (capacity.mode === 'off') return Promise.resolve(null);
        const key = hash(file, stat, rate);
        const dest = path.join(dir, key + '.m4a');
        if (fs.existsSync(dest)) return Promise.resolve(dest);
        if (tasks.has(key)) return tasks.get(key);
        if (!capacity.available() || tasks.size >= 12 || (failed.get(key) || 0) > Date.now()) {
            return Promise.resolve(nearest(file, stat, rate));
        }
        const task = next.then(async () => {
            const tmp = path.join(dir, randomUUID() + '.m4a');
            try {
                if (!capacity.available()) return null;
                await fs.promises.mkdir(dir, { recursive: true });
                await ffmpeg(['-protocol_whitelist', 'file', '-f', path.extname(file).toLowerCase() === '.m4a' ? 'mov' : path.extname(file).slice(1).toLowerCase(), '-i', file, '-map', '0:a:0', '-vn',
                    '-map_metadata', '-1', '-c:a', 'aac', '-b:a', rate + 'k', '-ac', '2',
                    ...(rate <= 112 ? ['-aac_coder', 'fast'] : []),
                    '-threads', '1', '-movflags', '+faststart', tmp]);
                const size = (await fs.promises.stat(tmp)).size;
                if (!size || size >= stat.size || version(await fs.promises.stat(file)) !== version(stat)) {
                    throw new Error('原文件更小或已更新');
                }
                await fs.promises.rename(tmp, dest);
                await prune(dest).catch(() => {});
                return dest;
            } catch (e) {
                if (failed.size >= 1000) failed.delete(failed.keys().next().value);
                failed.set(key, Date.now() + 600000);
                if (e.code === 'ENOENT' && e.syscall?.startsWith('spawn')) console.warn('未找到 FFmpeg，使用原文件');
                return null;
            } finally {
                await fs.promises.unlink(tmp).catch(() => {});
                tasks.delete(key);
            }
        });
        next = task;
        tasks.set(key, task);
        return task;
    }
    return { kbps, standard, prepare, cached, nearest, defaultRate, optimize, pending: () => tasks.size };
}

// Consume at most one quantum per waiting response, then go to the back of the queue.
// Node stream backpressure also bounds reads for slow and disconnected listeners.
class Bandwidth {
    constructor(kbps) {
        this.rate = Math.max(0, kbps) * 125;
        this.quantum = Math.max(512, Math.min(16384, Math.floor(this.rate / 25)));
        this.tokens = this.quantum;
        this.at = performance.now();
        this.waiters = [];
        this.metadata = [];
        this.primaryTurns = 0;
    }
    take(bytes, signal, background = false) {
        return new Promise(resolve => {
            (background ? this.metadata : this.waiters).push({ bytes, resolve, signal });
            if (!this.timer) this.pump();
        });
    }
    pump() {
        this.timer = null;
        const now = performance.now();
        this.tokens = Math.min(this.quantum * 2, this.tokens + (now - this.at) * this.rate / 1000);
        this.at = now;
        while (this.waiters.length || this.metadata.length) {
            // Three audio turns per metadata turn when both queues are busy.
            const secondary = this.metadata.length && (!this.waiters.length || this.primaryTurns >= 3);
            const queue = secondary ? this.metadata : this.waiters;
            const item = queue[0];
            if (!item.signal.aborted && this.tokens < item.bytes) {
                this.timer = setTimeout(() => this.pump(), Math.ceil((item.bytes - this.tokens) * 1000 / this.rate));
                return;
            }
            if (!item.signal.aborted) {
                this.tokens -= item.bytes;
                this.primaryTurns = secondary ? 0 : Math.min(3, this.primaryTurns + 1);
            }
            queue.shift().resolve();
        }
    }
    async *limit(source, { signal }, background = false) {
        for await (const chunk of source) {
            for (let i = 0; i < chunk.length && !signal.aborted; i += this.quantum) {
                const part = chunk.subarray(i, i + this.quantum);
                await this.take(part.length, signal, background);
                if (!signal.aborted) yield part;
            }
        }
    }
}

function byteRange(header, size) {
    if (!header) return null;
    const m = /^bytes=(\d*)-(\d*)$/i.exec(header);
    if (!m || (!m[1] && !m[2])) return false;
    const start = m[1] ? Number(m[1]) : Math.max(0, size - Number(m[2]));
    const end = m[1] && m[2] ? Math.min(size - 1, Number(m[2])) : size - 1;
    return start <= end && start < size ? { start, end } : false;
}

// Keep tag parsers on both clients, but avoid sending a fixed 1 MiB portion of the song.
// For MP4 we can skip mdat entirely even if the moov box is at the end.
async function tagBytes(file, size) {
    const fd = await fs.promises.open(file, 'r');
    try {
        async function read(at, count) {
            const data = Buffer.alloc(Math.max(0, Math.min(count, size - at, MAX_TAGS)));
            const { bytesRead } = await fd.read(data, 0, data.length, at);
            return data.subarray(0, bytesRead);
        }
        const h = await read(0, 12);
        if (h.length < 12) return Buffer.alloc(0);
        if (h.toString('ascii', 0, 3) === 'ID3') {
            const len = h.subarray(6, 10).reduce((n, b) => n * 128 + (b & 127), 0);
            return await read(0, 10 + len);
        }
        if (h.toString('ascii', 0, 4) === 'fLaC') {
            let end = 4;
            for (let i = 0; i < 128 && end < MAX_TAGS; i++) {
                const block = await read(end, 4);
                if (block.length < 4) break;
                end += 4 + block.readUIntBE(1, 3);
                if (block[0] & 128) break;
            }
            return await read(0, end);
        }
        if (h.toString('ascii', 4, 8) === 'ftyp') {
            const first = h.readUInt32BE();
            if (first < 8 || first > 4096) return Buffer.alloc(0);
            let pos = first;
            for (let i = 0; i < 128 && pos + 8 <= size; i++) {
                const box = await read(pos, 16);
                let len = box.readUInt32BE();
                if (len === 1 && box.length === 16) len = Number(box.readBigUInt64BE(8));
                if (len < 8 || pos + len > size) break;
                if (box.toString('ascii', 4, 8) === 'moov') {
                    return Buffer.concat([await read(0, first), await read(pos, Math.min(MAX_TAGS - first, len))]);
                }
                pos += len;
            }
        }
        return Buffer.alloc(0);
    } finally { await fd.close(); }
}

function installAudio(app, { root, guard, validPlaylist, variants }) {
    const kbps = Math.max(0, Number(process.env.AUDIO_KBPS) || 0);
    const budget = new Bandwidth(kbps);
    const sessions = new Map();
    let active = 0, preparing = 0;
    const timer = setInterval(() => {
        for (const [key, item] of sessions) if (Date.now() - item.at > 3600000) sessions.delete(key);
    }, 300000);
    timer.unref();

    async function serve(req, res, tags) {
        const { playlist, name } = req.params;
        const ext = path.extname(name).toLowerCase();
        if (!validPlaylist(playlist) || guard(playlist, req) || !MIME[ext] ||
            /[\/\\:\x00]/.test(name) || name.startsWith('.')) return res.sendStatus(404);
        const dir = path.join(root, playlist);
        const file = path.join(dir, name);
        if (!(await fs.promises.lstat(dir)).isDirectory()) return res.sendStatus(404);
        const stat = await fs.promises.lstat(file);
        if (!stat.isFile() || !stat.size) return res.sendStatus(404);
        let target = file;
        const session = String(req.query.sid || '');
        if (!tags && /^[\w-]{8,64}$/.test(session) && ['auto', 'lite'].includes(req.query.stream)) {
            // Pin a representation per playback. Switching bytes between Range requests corrupts decoders.
            const key = session + ':' + file + ':' + version(stat);
            if (!sessions.has(key)) {
                const bitrate = chooseBitrate({ mode: req.query.stream, active: Math.max(2, active + preparing + 1),
                    budget: kbps, standard: variants.standard, lite: variants.kbps });
                const hint = req.method === 'HEAD' && req.headers['x-caih-hint'] === '1';
                if (!hint) preparing++;
                // A cached copy starts immediately. The preferred rate can finish
                // in the background without changing the current decoder's bytes.
                const fallback = variants.nearest(file, stat, bitrate, bitrate);
                const limit = kbps || req.query.stream === 'lite' ? 9500 : 6800;
                const ready = variants.prepare(file, stat, bitrate);
                const pending = (fallback ? Promise.resolve(fallback) : Promise.race([ready,
                    new Promise(resolve => setTimeout(() => resolve(null), limit).unref())]))
                    .then(fileName => fileName || variants.nearest(file, stat, bitrate))
                    .finally(() => { if (!hint) preparing--; });
                if (sessions.size >= 10000) sessions.delete(sessions.keys().next().value);
                sessions.set(key, { pending, at: Date.now() });
            }
            const choice = sessions.get(key);
            choice.at = Date.now();
            target = (await choice.pending) || file;
        }
        if (res.destroyed) return;
        const info = target === file ? stat : await fs.promises.stat(target);
        const buffer = tags ? await variants.optimize(file + ':' + version(stat), await tagBytes(file, stat.size)) : null;
        const etag = '"' + (tags ? 'tags-' + createHash('sha256').update(buffer).digest('hex').slice(0,16) : version(info)) + '"';
        res.set({ 'Cache-Control': 'private, no-cache', 'ETag': etag, 'X-Content-Type-Options': 'nosniff',
            'Last-Modified': info.mtime.toUTCString() });
        if (req.fresh) return res.status(304).end();
        const size = tags ? buffer.length : info.size;
        const validator = req.headers['if-range'];
        const range = tags || (validator && validator !== etag && validator !== info.mtime.toUTCString())
            ? null : byteRange(req.headers.range, size);
        if (range === false) return res.status(416).set('Content-Range', 'bytes */' + size).end();
        const { start, end } = range || { start: 0, end: size - 1 };
        if (range) res.status(206).set('Content-Range', 'bytes ' + start + '-' + end + '/' + size);
        if (!tags) res.set('Accept-Ranges', 'bytes').set('X-Audio-Mode', target === file ? 'original' : 'lite');
        res.set('Content-Type', tags ? 'application/octet-stream' : MIME[path.extname(target).toLowerCase()]);
        res.set('Content-Length', String(end - start + 1));
        if (!size || req.method === 'HEAD') return res.end();
        const source = tags ? [buffer] : fs.createReadStream(target, { start, end, highWaterMark: 32768 });
        if (!tags) active++;
        try {
            if (budget.rate) await pipeline(source, (stream, options) => budget.limit(stream, options, tags), res);
            else await pipeline(source, res);
        } finally { if (!tags) active--; }
    }
    for (const [route, tags] of [['/tags/:playlist/:name', true], ['/:playlist/:name', false]]) {
        app.get(route, (req, res) => serve(req, res, tags).catch(() => {
            if (!res.headersSent && !res.destroyed) res.sendStatus(404);
            else res.destroy();
        }));
    }
}
module.exports = { publish, installAudio, createVariants, ffmpeg, byteRange, tagBytes, version, MIME, Bandwidth };
