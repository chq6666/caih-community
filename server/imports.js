'use strict';
const fs = require('node:fs');
const path = require('node:path');
const { randomUUID } = require('node:crypto');
const { pipeline } = require('node:stream/promises');
const express = require('express');
const { ffmpeg, publish, MIME } = require('./audio');
const { createSources, shortPlaylistId, PublicError } = require('./sources');

const safeError = e => e instanceof PublicError ? e.message : '音源或网络暂不可用，请稍后重试';
const active = job => job.state === 'queued' || job.state === 'running';
const fmt = { '.mp3': 'mp3', '.flac': 'flac', '.m4a': 'mov' };

async function download(response, file, limit, signal, progress) {
    const total = Number(response.headers.get('content-length')) || 0;
    if (total > limit || /^(text\/|application\/json)/i.test(response.headers.get('content-type') || '')) {
        await response.body.cancel();
        throw new PublicError(total > limit ? '文件超过大小限制' : '音源未返回音频，可能需要授权');
    }
    let size = 0, prefix = Buffer.alloc(0);
    await pipeline(response.body, async function* (chunks) {
        for await (const chunk of chunks) {
            size += chunk.length;
            if (size > limit) throw new PublicError('文件超过大小限制');
            if (prefix.length < 16) prefix = Buffer.concat([prefix, chunk.subarray(0, 16)]);
            progress(size, total);
            yield chunk;
        }
    }, fs.createWriteStream(file, { flags: 'wx' }), { signal });
    if (size < 1024 || (total && size !== total)) throw new PublicError('音频文件不完整');
    if (prefix.toString('ascii', 0, 4) === 'fLaC') return '.flac';
    if (prefix.toString('ascii', 4, 8) === 'ftyp') return '.m4a';
    if (prefix.toString('ascii', 0, 3) === 'ID3' || (prefix[0] === 255 && (prefix[1] & 0xe0) === 0xe0)) return '.mp3';
    throw new PublicError('音源未提供可用的 MP3、FLAC 或 M4A 文件');
}

async function tag(temp, ext, track, { picture, lrc }, signal) {
    const output = temp + ext;
    const esc = s => String(s || '').replace(/\0/g, '').replace(/[\\=;#\n]/g, '\\$&');
    const meta = [';FFMETADATA1', 'title=' + esc(track.name), 'artist=' + esc(track.artists),
        'album=' + esc(track.album), 'lyrics=' + esc(lrc)].join('\n');
    await fs.promises.writeFile(temp + '.txt', meta, { flag: 'wx' });
    const input = ['-protocol_whitelist', 'file', '-f', fmt[ext], '-i', temp,
        '-f', 'ffmetadata', '-i', temp + '.txt'];
    if (picture) {
        await fs.promises.writeFile(temp + '.pic', picture, { flag: 'wx' });
        input.push('-f', picture[0] === 255 ? 'mjpeg' : 'png_pipe', '-i', temp + '.pic');
    }
    const args = video => [...input, '-map', '0:a:0', '-map_metadata', '1', '-c:a', 'copy',
        ...(video ? ['-map', '2:v:0', '-c:v', 'copy', '-disposition:v:0', 'attached_pic'] : ['-vn']),
        ...(ext === '.m4a' ? ['-movflags', '+faststart'] : []), output];
    let durationMs;
    try {
        durationMs = await ffmpeg(args(!!picture), signal, true);
    } catch (e) {
        if (e.code === 'ENOENT') return temp; // FFmpeg is optional for original-file playback.
        if (!picture || signal.aborted) throw new PublicError('音频校验失败，请更换音质');
        durationMs = await ffmpeg(args(false), signal, true);
    }
    if (durationMs && track.durationMs > 10000 && durationMs + Math.max(4000, track.durationMs * 0.1) < track.durationMs) {
        throw new PublicError('音源仅返回片段，已跳过，请更换音源');
    }
    return output;
}

function installImports(app, options) {
    const { root, sanitizeName, writable, maxBytes, variants } = options;
    const sources = options.sources || createSources();
    const jobs = new Map();
    const queue = [];
    let busy = false;
    const route = fn => async (req, res) => {
        res.set('Cache-Control', 'no-store');
        try { res.json({ code: 0, ...await fn(req) }); }
        catch (error) { res.status(error instanceof PublicError ? 400 : 502).json({ code: 1, msg: safeError(error) }); }
    };
    function snapshot(job, after = 0) {
        return { id: job.id, source: job.source.id, sourceName: job.sourceName, state: job.state, target: job.target, total: job.items.length, done: job.log.length,
            current: job.current, added: job.added, skipped: job.skipped, failed: job.failed,
            log: job.log.slice(after, after + 60) };
    }
    async function importOne(job, item) {
        const source = job.source;
        const dir = path.join(root, job.target);
        const label = item.label;
        const duplicate = () => fs.readdirSync(dir).some(name => {
            const ext = path.extname(name);
            return MIME[ext.toLowerCase()] && path.basename(name, ext) === label;
        });
        const check = () => {
            const error = writable(job.target, job.user);
            if (error) throw new PublicError(error);
        };
        check();
        if (duplicate()) return 'skipped';
        const signal = AbortSignal.any([job.abort.signal, AbortSignal.timeout(240000)]);
        job.current = '正在获取 · ' + label;
        const track = await source.lookup(item.id);
        const candidates = source.candidates?.(job.quality) || [source];
        let lastFailure;
        for (const candidate of candidates) {
            signal.throwIfAborted();
            const temp = path.join(dir, '.import-' + randomUUID());
            const routeName = (await candidate.info()).name;
            let committing = false;
            try {
                job.current = '正在连接' + routeName + ' · ' + label;
                const response = await candidate.open(track, job.quality, signal);
                const ext = await download(response, temp, maxBytes, signal, (size, total) => {
                    const percent = total ? ' ' + Math.min(100, Math.floor(size * 100 / total)) + '%' : '';
                    job.current = routeName + ' · 下载中 · ' + label + percent;
                });
                // Catch very short previews even if FFmpeg is unavailable.
                if (track.durationMs > 60000 && fs.statSync(temp).size < track.durationMs * 4) {
                    throw new PublicError('音源仅返回片段，已跳过，请更换音源');
                }
                job.current = '正在整理封面与歌词 · ' + label;
                const metadata = await source.metadata(track);
                signal.throwIfAborted();
                const tagged = await tag(temp, ext, track, metadata, signal);
                signal.throwIfAborted();
                committing = true;
                check();
                if (duplicate()) return 'skipped';
                const dest = path.join(dir, label + ext);
                publish(tagged, dest);
                await fs.promises.unlink(tagged).catch(() => {});
                if (fs.existsSync(dest)) variants.prepare(dest, fs.statSync(dest));
                return { original: tagged === temp, routeName };
            } catch (error) {
                if (committing || signal.aborted || ['ENOSPC', 'EROFS', 'EACCES', 'EPERM'].includes(error.code)) throw error;
                lastFailure = error;
            } finally {
                for (const suffix of ['', '.txt', '.pic', ...Object.keys(MIME)]) {
                    await fs.promises.unlink(temp + suffix).catch(() => {});
                }
            }
        }
        throw lastFailure || new PublicError('没有匹配的线路');
    }
    async function run() {
        if (busy) return;
        busy = true;
        try {
            while (queue.length) {
                const job = queue.shift();
                if (!active(job)) continue;
                job.state = 'running';
                const item = job.items[job.log.length];
                try {
                    const result = await importOne(job, item);
                    if (result === 'skipped') {
                        job.skipped++;
                        job.log.push('已存在 · ' + item.label);
                    } else {
                        job.added++;
                        job.log.push('已添加 · ' + item.label + ' · ' + result.routeName +
                            (result.original ? '（保留原标签）' : ''));
                    }
                } catch (e) {
                    if (!job.abort.signal.aborted) {
                        job.failed++;
                        job.log.push('失败 · ' + item.label + ' · ' + safeError(e));
                    }
                }
                job.current = '';
                if (job.abort.signal.aborted) job.state = 'cancelled';
                else if (job.log.length === job.items.length) job.state = 'done';
                else { job.state = 'queued'; queue.push(job); } // round-robin across users
                if (!active(job)) job.finished = Date.now();
            }
        } finally { busy = false; }
    }

    app.get('/cloud/sources', route(() => sources.list()));
    app.get('/cloud/source', route(req => sources.get(req.query.source).info()));
    app.get('/cloud/search', route(async req => {
        const q = String(req.query.q || '').trim();
        if (!q || q.length > 100) throw new PublicError('请输入歌曲名称或歌手');
        return { tracks: await sources.get(req.query.source).search(q) };
    }));
    app.get('/cloud/short/:code', route(async req => {
        const source = sources.get(req.query.source);
        return source.playlist(await shortPlaylistId(req.params.code));
    }));
    app.get('/cloud/playlist/:id', route(req => {
        if (!/^\d{1,16}$/.test(req.params.id)) throw new PublicError('歌单编号无效');
        return sources.get(req.query.source).playlist(req.params.id);
    }));
    app.post('/cloud/jobs', express.json({ limit: '512kb' }), route(async req => {
        const { id, user, target, quality, items } = req.body || {};
        if (!/^[a-f0-9-]{32,40}$/i.test(id) || typeof id !== 'string' || typeof user !== 'string' ||
            !user.trim() || user.length > 20 || typeof target !== 'string' ||
            !Array.isArray(items) || !items.length || items.length > 1000) throw new PublicError('请检查歌曲和目标歌单');
        const clean = items.map(t => {
            const label = sanitizeName(t?.label, 60);
            if (!Number.isSafeInteger(t?.id) || t.id < 1 || typeof t.label !== 'string' ||
                !label || label.startsWith('.')) throw new PublicError('曲目编号或名称无效');
            return { id: t.id, label };
        });
        const error = writable(target, user);
        if (error) throw new PublicError(error);
        const source = sources.get(req.body.source);
        const info = await source.info();
        if (!info.qualities.includes(quality)) throw new PublicError('该音质暂不可用');
        for (const [key, job] of jobs) {
            if (job.finished && (jobs.size >= 200 || Date.now() - job.finished > 86400000)) jobs.delete(key);
        }
        if (jobs.has(id)) {
            const job = jobs.get(id);
            if (job.user !== user || job.target !== target || job.source !== source || job.quality !== quality ||
                JSON.stringify(clean) !== JSON.stringify(job.items)) throw new PublicError('任务编号已使用');
            return snapshot(job);
        }
        if (queue.length >= 20 || [...jobs.values()].some(j => active(j) && j.user === user)) {
            throw new PublicError('已有任务在处理，请稍后再试');
        }
        const job = { id, user, target, quality, source, sourceName: info.name, items: clean, state: 'queued', added: 0, skipped: 0,
            failed: 0, log: [], current: '', abort: new AbortController() };
        jobs.set(id, job);
        queue.push(job);
        setImmediate(run);
        return snapshot(job);
    }));
    const find = req => {
        const job = jobs.get(req.params.id);
        if (!job) throw new PublicError('任务不存在或已过期，请刷新歌单');
        return job;
    };
    app.get('/cloud/jobs/:id', route(req => snapshot(find(req), Math.max(0, Number(req.query.after) || 0))));
    app.post('/cloud/jobs/:id/cancel', route(req => {
        const job = find(req);
        if (active(job)) {
            job.abort.abort();
            if (job.state === 'queued') { job.state = 'cancelled'; job.finished = Date.now(); }
        }
        return snapshot(job);
    }));
}
module.exports = { installImports };
