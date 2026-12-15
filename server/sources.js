'use strict';
const fs = require('node:fs');
const path = require('node:path');
const providers = require('./providers');
const { Worker } = require('node:worker_threads');
const { randomUUID } = require('node:crypto');

class PublicError extends Error {}
const headers = { Referer: 'https://music.163.com/', 'User-Agent': 'Mozilla/5.0', Cookie: 'os=pc' };
const official = ['music.163.com', 'music.126.net', 'music.163.net', '163cn.tv'];
function allowed(url, domains) {
    return ['https:', 'http:'].includes(url.protocol) && !url.username && !url.password &&
        domains.some(d => url.host === d || (!url.port && url.hostname.endsWith('.' + d)));
}
async function request(raw, domains, signal, api = false) {
    let url;
    try { url = new URL(raw); } catch { throw new PublicError('音源没有返回有效地址'); }
    for (let i = 0; i < 6; i++) {
        if (!allowed(url, domains)) throw new PublicError('音源返回了未配置的下载域名');
        const res = await fetch(url, { redirect: 'manual', signal, headers: api ? headers : undefined });
        if (res.status === 200) return res;
        await res.body?.cancel();
        if (![301, 302, 303, 307, 308].includes(res.status) || !res.headers.get('location')) break;
        url = new URL(res.headers.get('location'), url);
    }
    throw new PublicError('音源未提供可用的文件');
}
async function limited(res, limit) {
    const chunks = [];
    let size = 0;
    for await (const chunk of res.body) {
        size += chunk.length;
        if (size > limit) throw new PublicError('音源数据过大');
        chunks.push(chunk);
    }
    return Buffer.concat(chunks);
}
async function netease(route, params) {
    const url = 'https://music.163.com/api/' + route + '?' + new URLSearchParams(params);
    const res = await request(url, official, AbortSignal.timeout(12000), true);
    const json = JSON.parse((await limited(res, 8 * 1024 * 1024)).toString('utf8'));
    if (json.code !== 200) throw new PublicError('暂时无法读取歌曲，请稍后再试');
    return json;
}
function normalize(t) {
    const al = t.al || t.album;
    return { id: Number(t.id), name: t.name, artists: (t.ar || t.artists || []).map(a => a.name).join(' / '),
        album: al?.name || '', cover: al?.picUrl || '', durationMs: Number(t.dt || t.duration) || 0 };
}
function publicTrack(t) {
    return { id: t.id, name: t.name, artists: t.artists || '', album: t.album || '' };
}
function createLx(file) {
    let worker, ready;
    const pending = new Map();
    function invoke(id, data) {
        return new Promise((resolve, reject) => {
            const timer = setTimeout(() => {
                pending.delete(id);
                reject(new PublicError('云端音源响应超时'));
                worker?.terminate();
            }, 20000);
            pending.set(id, result => {
                clearTimeout(timer);
                pending.delete(id);
                if (result?.error || !result) reject(new PublicError('云端音源暂不可用'));
                else resolve(result);
            });
            if (data) worker.postMessage({ id, ...data });
        });
    }
    function init() {
        if (!ready) {
            worker = new Worker(path.join(__dirname, 'lx-worker.js'), { workerData: path.resolve(file) });
            worker.on('message', data => pending.get(data.id || 'init')?.(data));
            worker.on('error', () => console.error('云端音源加载失败，请检查脚本兼容性'));
            worker.on('exit', () => {
                for (const done of pending.values()) done(null);
                ready = worker = null;
            });
            ready = invoke('init').then(({ qualities }) => {
                const list = qualities.filter(q => typeof q === 'string' && /^[\w-]{1,24}$/.test(q));
                if (!list.length) throw new PublicError('音源未提供网易云音质');
                return list;
            });
        }
        return ready;
    }
    return { init, async resolve(track, quality) {
        await init();
        return (await invoke(randomUUID(), { track: publicTrack(track), quality })).url;
    } };
}

const readJson = file => JSON.parse(fs.readFileSync(file, 'utf8').replace(/^\uFEFF/, ''));
function createSource(spec = {}) {
    const { type = 'netease', file, name, id = type } = spec;
    const catalog = type === 'catalog' ? readJson(file) : null;
    const lx = type === 'lx' ? createLx(file) : null;
    const provider = Object.hasOwn(providers.definitions, type) ? providers.definitions[type] : null;
    if (!catalog && !lx && !provider) throw new Error('未知的服务端音源类型 ' + type);
    const extraHosts = spec.hosts ?? (process.env.MUSIC_HOSTS || '').split(',');
    const hosts = [...official, ...(provider ? [provider.host] : []),
        ...extraHosts.map(s => s.trim().toLowerCase()).filter(Boolean)];
    const tracks = new Map();
    if (catalog) {
        for (const t of catalog.tracks) {
            if (!Number.isSafeInteger(t.id) || t.id < 1 || !t.name || !t.urls || tracks.has(t.id)) {
                throw new Error('曲库中每首歌都需要唯一的正整数 id、name 和 urls');
            }
            tracks.set(t.id, t);
        }
    }
    async function details(ids) {
        for (let i = 0; i < ids.length; i += 60) {
            const data = await netease('v3/song/detail', { c: JSON.stringify(ids.slice(i, i + 60).map(id => ({ id }))) });
            for (const t of data.songs || []) {
                if (tracks.size >= 3000) tracks.delete(tracks.keys().next().value);
                tracks.set(t.id, normalize(t));
            }
        }
        return ids.map(id => tracks.get(id)).filter(Boolean);
    }
    return {
        id, type,
        async info() {
            const qualities = catalog ? [...new Set([...tracks.values()].flatMap(t => Object.keys(t.urls)))]
                : lx ? await lx.init() : provider.qualities;
            return { id, name: name || catalog?.name || provider?.name || '云端洛雪',
                qualities: qualities.filter(q => /^[a-zA-Z0-9_-]{1,24}$/.test(q)), playlists: !catalog,
                catalog: catalog ? 'local:' + id : 'wy' };
        },
        async search(q) {
            if (catalog) return [...tracks.values()].filter(t => [t.name, t.artists, t.album].join(' ').toLowerCase()
                .includes(q.toLowerCase())).slice(0, 50).map(publicTrack);
            const json = await netease('search/get/web', { s: q, type: 1, limit: 30, offset: 0 });
            return (json.result?.songs || []).map(normalize).map(publicTrack);
        },
        async playlist(id) {
            if (catalog) throw new PublicError('此曲库只支持单曲搜索');
            const pl = (await netease('v6/playlist/detail', { id, n: 1000 })).playlist;
            if (!pl) throw new PublicError('未找到歌单');
            const ids = (pl.trackIds || pl.tracks || []).map(t => t.id);
            if (ids.length > 1000) throw new PublicError('一次最多导入 1000 首');
            const list = pl.tracks?.length === ids.length ? pl.tracks.map(normalize) : await details(ids);
            return { name: pl.name, tracks: list.map(publicTrack) };
        },
        async lookup(id) {
            const t = tracks.get(id) || (!catalog && (await details([id]))[0]);
            if (!t) throw new PublicError('歌曲不存在或暂不可用');
            return t;
        },
        async open(track, quality, signal) {
            const json = async raw => {
                const res = await request(raw, [provider.host], AbortSignal.any([signal, AbortSignal.timeout(12000)]));
                return JSON.parse((await limited(res, 256 * 1024)).toString('utf8'));
            };
            const url = catalog ? track.urls[quality] : lx ? await lx.resolve(track, quality)
                : await providers.resolve(type, track.id, quality, json);
            if (!url || typeof url !== 'string') throw new PublicError('该歌曲没有此音质');
            return request(url, hosts, AbortSignal.any([signal, AbortSignal.timeout(120000)]));
        },
        async metadata(track) {
            const cover = async () => {
                if (!track.cover) return null;
                const url = catalog ? track.cover : track.cover.replace(/^http:/, 'https:') + '?param=400y400';
                const data = await limited(await request(url, hosts, AbortSignal.timeout(8000)), 750000);
                return data[0] === 255 && data[1] === 216 || data.toString('ascii', 1, 4) === 'PNG' ? data : null;
            };
            const lyrics = async () => {
                if (catalog) return track.lyrics || '';
                const l = await netease('song/lyric', { id: track.id, lv: 1, kv: 1, tv: -1 });
                return [...new Set([l.lrc?.lyric, l.tlyric?.lyric].filter(Boolean))].join('\n');
            };
            const [picture, lrc] = await Promise.all([cover().catch(() => null), lyrics().catch(() => '')]);
            return { picture, lrc: String(lrc).slice(0, 60000) };
        }
    };
}

// All sources are chosen by the administrator. Only opaque ids are accepted over HTTP.
function createSources() {
    const filename = process.env.MUSIC_SOURCES_FILE || path.join(__dirname, '..', 'sources.local.json');
    let config;
    if (process.env.MUSIC_SOURCES_FILE || fs.existsSync(filename)) config = readJson(filename);
    else if (process.env.MUSIC_CATALOG) config = { sources: [{ type: 'catalog', file: process.env.MUSIC_CATALOG }] };
    else if (process.env.LX_SOURCE_FILE) config = { sources: [{ type: 'lx', file: process.env.LX_SOURCE_FILE }] };
    else config = { defaultSource: 'auto', auto: ['helloworld', 'gd', 'xingchen', 'qixian'],
        sources: Object.keys(providers.definitions).map(type => ({ type })) };
    if (!Array.isArray(config.sources) || !config.sources.length || config.sources.length > 16)
        throw new Error('请在配置中指定 1 到 16 个音源');
    const sources = new Map();
    for (const raw of config.sources) {
        const spec = { ...raw, id: raw.id ?? raw.type };
        if (typeof spec.id !== 'string' || !/^[a-z0-9_-]{1,32}$/.test(spec.id) || sources.has(spec.id))
            throw new Error('音源 id 必须唯一，且只包含小写字母、数字、下划线和连字符');
        if (spec.file) spec.file = path.resolve(path.dirname(filename), spec.file);
        sources.set(spec.id, createSource(spec));
    }
    // Auto is opt-in per job. Only interchangeable native wy routes share song ids.
    if (config.auto) {
        if (!Array.isArray(config.auto) || config.auto.length < 2 || config.auto.length > 6 ||
            new Set(config.auto).size !== config.auto.length || sources.has('auto'))
            throw new Error('自动模式需要 2 到 6 个不重复的内置音源');
        const options = config.auto.map(id => sources.get(id));
        if (options.some(item => !item || !Object.hasOwn(providers.definitions, item.type)))
            throw new Error('自动模式只支持同一曲库的内置音源');
        const capabilities = source => providers.definitions[source.type].qualities;
        const qualities = [...new Set(options.flatMap(capabilities))].filter(q =>
            options.filter(s => capabilities(s).includes(q)).length >= 2);
        if (!qualities.length) throw new Error('所选音源没有共同音质');
        sources.set('auto', {
            ...options[0], id: 'auto',
            async info() { return { id: 'auto', name: '自动换源', catalog: 'wy', playlists: true, qualities }; },
            candidates(quality) { return options.filter(s => capabilities(s).includes(quality)).slice(0, 3); }
        });
    }
    const defaultId = config.defaultSource ?? sources.keys().next().value;
    if (!sources.has(defaultId)) throw new Error('默认音源不存在');
    function get(id = defaultId) {
        if (!sources.has(id)) throw new PublicError('该音源不可用，请重新选择');
        return sources.get(id);
    }
    async function list() {
        const infos = await Promise.allSettled([...sources.values()].map(s => s.info()));
        const choices = infos.filter(r => r.status === 'fulfilled' && r.value.qualities.length).map(r => r.value);
        if (!choices.length) throw new PublicError('暂无可用音源，请联系服务管理员');
        choices.sort((a,b) => Number(b.id === defaultId) - Number(a.id === defaultId));
        return { defaultSource: choices.find(s => s.id === defaultId)?.id || choices[0].id, sources: choices };
    }
    return { get, list };
}

async function shortPlaylistId(code) {
    if (!/^[a-zA-Z0-9_-]{1,80}$/.test(code)) throw new PublicError('歌单短链接无效');
    let url = new URL('https://163cn.tv/' + code);
    const signal = AbortSignal.timeout(10000);
    for (let i = 0; i < 5; i++) {
        if (!allowed(url, ['163cn.tv', 'music.163.com'])) break;
        const id = url.href.match(/[?&]id=(\d{1,16})(?!\d)/)?.[1];
        if (id && url.href.includes('playlist')) return id;
        url.protocol = 'https:';
        const res = await fetch(url, { redirect: 'manual', signal });
        await res.body?.cancel();
        const next = res.headers.get('location');
        if (!next || res.status < 300 || res.status >= 400) break;
        url = new URL(next, url);
    }
    throw new PublicError('未识别歌单，请粘贴歌单编号或完整链接');
}
module.exports = { createSource, createSources, shortPlaylistId, PublicError };
