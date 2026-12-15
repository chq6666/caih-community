const express = require('express');
const fs = require('fs');
const path = require('path');
const app = express();
const PORT = Number(process.env.PORT || 31415);
const http = require('http');
const { randomUUID } = require('node:crypto');
const { pipeline } = require('node:stream/promises');
const { installAudio, publish, createVariants } = require('./server/audio');
const { installImports } = require('./server/imports');
const { installRooms } = require('./server/rooms');
const ROOT = path.resolve(process.env.MUSIC_ROOT || __dirname);
require('./server/settings').configure(ROOT);
const { createCapacity, installTextCompression } = require('./server/capacity');
const capacity = createCapacity();
const variants = createVariants(ROOT, capacity);
const encoder = require('./server/encoder').checkEncoder(ROOT);
fs.mkdirSync(path.join(ROOT, 'music'), { recursive: true });
app.disable('x-powered-by');
installTextCompression(app, capacity);
app.get('/health', (req, res) => res.set('Cache-Control', 'no-store').json({
    ok: true, service: 'caih', version: 2, compression: capacity.status(),
    encoder, audio: { autoKbps: variants.standard, liteKbps: variants.kbps, pending: variants.pending(),
        budgetKbps: Math.max(0, Number(process.env.AUDIO_KBPS) || 0) }
}));

/* ==========================================================================
   歌单体系
   - music*  ：服务器默认公开歌单（由服务器作者手动维护），任何人可读取、可提交新歌
   - yh*     ：用户歌单，目录名 `yh<用户>_<歌单名>`，元数据存在目录内 playlist.json：
                 { "owner": "用户", "name": "歌单名", "isPublic": true/false, "createdAt": ... }
   - 私有歌单（isPublic=false）：/music-list、/lyrics、静态音频文件都必须带 ?u=<主人> 才能访问
   - 上传（POST /upload）：music* 任何用户可传；yh* 只有歌单主人可传
   ========================================================================== */

const USER_DIR_RE = /^yh/;
const SERVER_DIR_RE = /^music\d*$/;
const ALLOWED_EXTS = ['.mp3', '.flac', '.m4a'];
const MAX_UPLOAD_BYTES = 300 * 1024 * 1024;
const MAX_PLAYLISTS = 200;

/** 清洗文件名/歌单名：去掉路径分隔符和 Windows 非法字符 */
function sanitizeName(s, maxLen) {
    const cleaned = String(s || '')
        .replace(/[\\/:*?"<>|\r\n\0\t]/g, '')
        .replace(/\s+/g, ' ')
        .trim();
    return cleaned.slice(0, maxLen);
}

function listSongFiles(dirName) {
    try {
        return fs.readdirSync(path.join(ROOT, dirName))
            .filter(f => !f.startsWith('.') && ALLOWED_EXTS.includes(path.extname(f).toLowerCase()));
    } catch (e) {
        return [];
    }
}

function readPlaylistMeta(dirName) {
    try {
        const meta = JSON.parse(fs.readFileSync(path.join(ROOT, dirName, 'playlist.json'), 'utf8'));
        return {
            id: dirName,
            kind: 'user',
            name: sanitizeName(meta.name, 40) || dirName,
            owner: String(meta.owner || ''),
            isPublic: meta.isPublic !== false,
            songCount: listSongFiles(dirName).length,
        };
    } catch (e) {
        return null;
    }
}

/** 歌单访问校验：返回 null=允许；否则返回错误文案。私有歌单要求 ?u=主人 */
function playlistGuard(playlistId, req) {
    if (!USER_DIR_RE.test(playlistId)) return null;      // music* 全公开
    const meta = readPlaylistMeta(playlistId);
    if (!meta) return '歌单不存在';
    if (!meta.isPublic && meta.owner !== String(req.query.u || '')) return '私有歌单，仅主人可见';
    return null;
}

/** 防目录穿越：歌单 id 只允许 music 系/yh 系加中文、字母、数字、下划线、连字符 */
function validPlaylistId(id) {
    return typeof id === 'string' && /^(music\d*|yh[\w\-\u4e00-\u9fa5]{0,64})$/.test(String(id || ''));
}

function naturalSort(a, b) {
    const na = a.match(/(\d+)$/), nb = b.match(/(\d+)$/);
    if (na && nb) {
        const base = a.slice(0, a.length - na[1].length);
        const baseb = b.slice(0, b.length - nb[1].length);
        if (base !== baseb) return base < baseb ? -1 : 1;
        return Number(na[1]) - Number(nb[1]);
    }
    return a < b ? -1 : 1;
}

function readMusicFiles(dir, playlistId) {
    const supportedExtensions = ['.mp3', '.flac', '.m4a']; // 支持的音乐文件扩展名
    const files = fs.readdirSync(dir); // 同步读取目录内容
    const musicFiles = files.filter(file => supportedExtensions.includes(path.extname(file).toLowerCase()));

    const escape = text => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;');
    return musicFiles.filter(file => !file.startsWith('.')).map(file =>
        `<li data-src="/${encodeURIComponent(playlistId)}/${encodeURIComponent(file)}" data-tags="1">${escape(path.parse(file).name)}</li>`
    ).join('');
}

// 路由，返回音乐列表HTML
app.get('/music-list/:playlistId', (req, res) => {
    const playlistId = req.params.playlistId; // 获取歌单ID参数
    if (!validPlaylistId(playlistId)) return res.status(404).send('bad playlist id');
    const guardErr = playlistGuard(playlistId, req);
    if (guardErr) return res.status(404).send(guardErr);
    const musicDir = path.join(ROOT, playlistId); // 根据歌单ID获取目录路径

    try {
        // 读取音乐文件并返回音乐列表HTML
        const musicListHTML = `<ul id="playlist">${readMusicFiles(musicDir, playlistId)}</ul>`;
        res.send(musicListHTML);
    } catch (e) {
        res.status(404).send('playlist not found');
    }
});
// 路由，返回歌词文件
app.get('/lyrics/:playlistId/:song', (req, res) => {
    const playlistId = req.params.playlistId;
    if (!validPlaylistId(playlistId)) return res.status(404).send('bad playlist id');
    const guardErr = playlistGuard(playlistId, req);
    if (guardErr) return res.status(404).send(guardErr);
    const songName = sanitizeName(path.basename(String(req.params.song)), 120);
    const lyricsPath = path.join(ROOT, playlistId, `${songName}.lrc`);

    // 确保使用UTF-8读取歌词文件
    fs.readFile(lyricsPath, 'utf8', (err, data) => {
        if (err) {
            res.status(404).send('Lyrics not found');
        } else {
            res.send(data);  // 返回UTF-8格式的歌词内容
        }
    });
});

/* ==========================================================================
   全歌单索引 / 建歌单 / 上传
   ========================================================================== */

/**
 * 全歌单索引：服务器默认公开歌单（music*）+ 用户歌单（yh*，公开的都列出；
 * 私有的也列出但带 owner/isPublic 标记，客户端只展示自己的私有歌单）。
 */
app.get('/playlists', (req, res) => {
    let names = [];
    try {
        names = fs.readdirSync(ROOT, { withFileTypes: true })
            .filter(d => d.isDirectory()).map(d => d.name);
    } catch (e) {
        return res.json({ code: 1, msg: 'scan failed', playlists: [] });
    }

    const serverDirs = names.filter(n => SERVER_DIR_RE.test(n)).sort(naturalSort);
    const userDirs = names.filter(n => USER_DIR_RE.test(n)).sort((a, b) => a.localeCompare(b));

    const playlists = [];
    serverDirs.forEach(id => {
        if (playlists.length >= MAX_PLAYLISTS) return;
        playlists.push({
            id,
            kind: 'server',
            name: id,
            owner: 'server',
            isPublic: true,
            songCount: listSongFiles(id).length,
        });
    });
    userDirs.forEach(id => {
        if (playlists.length >= MAX_PLAYLISTS) return;
        const meta = readPlaylistMeta(id);
        if (meta) playlists.push(meta);
        // 没有 playlist.json 的历史遗留目录不暴露
    });

    res.json({ code: 0, playlists });
});

/** 用户创建歌单：POST /create-playlist?user=<用户>&name=<歌单名>&pub=1|0 */
app.post('/create-playlist', (req, res) => {
    const user = sanitizeName(req.query.user, 20);
    const name = sanitizeName(req.query.name, 40);
    const isPublic = String(req.query.pub || '1') !== '0';
    if (!user) return res.json({ code: 1, msg: '缺少用户名' });
    if (!name) return res.json({ code: 1, msg: '缺少歌单名' });

    const id = `yh${user}_${name}`;
    if (!validPlaylistId(id)) return res.json({ code: 1, msg: '用户名和歌单名请使用中英文、数字、下划线或短横线' });
    const dir = path.join(ROOT, id);
    if (fs.existsSync(dir)) {
        // 已存在：如果是本人的，直接复用；别人的报错
        const meta = readPlaylistMeta(id);
        if (meta && meta.owner === user) return res.json({ code: 0, id, existed: true });
        return res.json({ code: 2, msg: '同名歌单已存在' });
    }
    try {
        fs.mkdirSync(dir, { recursive: true });
        fs.writeFileSync(path.join(dir, 'playlist.json'), JSON.stringify({
            owner: user, name, isPublic: isPublic, createdAt: Date.now(),
        }, null, 2));
        res.json({ code: 0, id });
    } catch (e) {
        res.json({ code: 1, msg: '创建失败：' + e.message });
    }
});

/**
 * 上传歌曲（raw body，APP 直接把音频字节 POST 上来，服务端流式写盘，不占内存）：
 *   POST /upload?target=<歌单id>&user=<用户>&name=<歌名>&ext=<mp3|flac|m4a>&dup=skip|rename
 *   · target 为 music*  → 服务器默认公开歌单，任何用户都能提交
 *   · target 为 yh*     → 只有歌单主人能传
 *   · dup=skip（默认）：同名同格式已存在 → 返回 {code:0, existed:true}，不重复下载/上传
 *     dup=rename：存成 歌名(1).mp3
 */
function writable(target, user) {
    if (!validPlaylistId(target) || !user) return '歌单或用户名无效';
    try {
        if (!fs.lstatSync(path.join(ROOT, target)).isDirectory()) return '歌单不存在';
    } catch { return '歌单不存在'; }
    if (SERVER_DIR_RE.test(target)) return null;
    const meta = readPlaylistMeta(target);
    if (!meta || meta.owner !== user) return '只能添加到自己的歌单';
    return meta.songCount >= 500 ? '歌单歌曲数已达上限' : null;
}

// Keep the raw endpoint for older clients. Do not publish incomplete files.
app.post('/upload', async (req, res) => {
    const { target, user } = req.query;
    const name = sanitizeName(req.query.name, 60);
    const ext = '.' + String(req.query.ext || '').replace(/^\./, '').toLowerCase();
    const error = writable(target, user);
    if (error || !name || name.startsWith('.') || !ALLOWED_EXTS.includes(ext)) {
        return res.json({ code: 1, msg: error || '文件名或格式无效' });
    }
    const dir = path.join(ROOT, target);
    const file = name + ext;
    const rename = req.query.dup === 'rename';
    if (!rename && fs.existsSync(path.join(dir, file))) return res.json({ code: 0, existed: true, file });
    if (+req.headers['content-length'] > MAX_UPLOAD_BYTES) return res.status(413).json({ code: 1, msg: '文件过大' });
    const tmp = path.join(dir, '.upload-' + randomUUID());
    let bytes = 0;
    try {
        await pipeline(req, async function* (chunks) {
            for await (const chunk of chunks) {
                bytes += chunk.length;
                if (bytes > MAX_UPLOAD_BYTES) throw new Error('文件过大');
                yield chunk;
            }
        }, fs.createWriteStream(tmp, { flags: 'wx' }));
        if (!bytes || writable(target, user)) throw new Error('写入失败');
        let dest = file;
        for (let n = 1; fs.existsSync(path.join(dir, dest)); n++) {
            if (!rename) return res.json({ code: 0, existed: true, file });
            dest = name + '(' + n + ')' + ext;
        }
        const targetFile = path.join(dir, dest);
        publish(tmp, targetFile);
        await fs.promises.unlink(tmp).catch(() => {});
        if (fs.existsSync(targetFile)) variants.prepare(targetFile, fs.statSync(targetFile));
        res.json({ code: 0, file: dest, bytes });
    } catch {
        if (!res.destroyed) res.status(bytes > MAX_UPLOAD_BYTES ? 413 : 400).json({ code: 1, msg: '上传中断或写入失败' });
    } finally { await fs.promises.unlink(tmp).catch(() => {}); }
});

/**
 * 删除自己创建的歌单（连同歌曲文件）：POST /delete-playlist?user=<用户>&target=<歌单id>
 * 服务器默认公开歌单（music*）不允许通过接口删除。
 */
app.post('/delete-playlist', (req, res) => {
    const target = sanitizeName(req.query.target, 64);
    const user = sanitizeName(req.query.user, 20);
    if (!validPlaylistId(target) || !USER_DIR_RE.test(target)) return res.json({ code: 3, msg: '服务器默认歌单不允许删除' });
    const meta = readPlaylistMeta(target);
    if (!meta) return res.json({ code: 1, msg: '歌单不存在' });
    if (meta.owner !== user) return res.json({ code: 3, msg: '只能删除自己创建的歌单' });
    try {
        fs.rmSync(path.join(ROOT, target), { recursive: true, force: true });
        res.json({ code: 0 });
    } catch (e) {
        res.json({ code: 1, msg: '删除失败：' + e.message });
    }
});

/**
 * 删除歌单中的一首歌（连同音频文件）：POST /delete-song?user=<用户>&target=<歌单id>&file=<文件名>
 * 只允许删除自己创建的歌单里的歌。
 */
app.post('/delete-song', (req, res) => {
    const target = sanitizeName(req.query.target, 64);
    const user = sanitizeName(req.query.user, 20);
    const file = sanitizeName(req.query.file, 120);
    if (!validPlaylistId(target) || !USER_DIR_RE.test(target)) return res.json({ code: 3, msg: '服务器默认歌单不支持删除歌曲' });
    const meta = readPlaylistMeta(target);
    if (!meta) return res.json({ code: 1, msg: '歌单不存在' });
    if (meta.owner !== user) return res.json({ code: 3, msg: '只能删除自己歌单里的歌曲' });
    const safeFile = sanitizeName(path.basename(file), 120);
    if (!ALLOWED_EXTS.includes(path.extname(safeFile).toLowerCase())) return res.json({ code: 1, msg: '文件名无效' });
    const full = path.join(ROOT, target, safeFile);
    if (!fs.existsSync(full)) return res.json({ code: 1, msg: '歌曲不存在' });
    try {
        fs.unlinkSync(full);
        // 顺带删掉同名歌词文件（如果有）
        const lrc = full.replace(/\.(mp3|flac|m4a)$/i, '.lrc');
        if (fs.existsSync(lrc)) { try { fs.unlinkSync(lrc); } catch (e) {} }
        res.json({ code: 0 });
    } catch (e) {
        res.json({ code: 1, msg: '删除失败：' + e.message });
    }
});

// Serve only the player and its assets. Source code, provider files, caches and keys stay private.
app.get(['/', '/index.html'], (req, res) => res.sendFile(path.join(__dirname, 'index.html')));
app.get('/vendor/tags.js', (req, res) => res.sendFile(require.resolve('jsmediatags/dist/jsmediatags.min.js')));
app.use('/video', express.static(path.join(ROOT, 'video'), { index: false }));
app.use('/web', express.static(path.join(__dirname, 'web'), { index: false }));
installImports(app, { root: ROOT, sanitizeName, writable, maxBytes: MAX_UPLOAD_BYTES, variants });
installAudio(app, { root: ROOT, guard: playlistGuard, validPlaylist: validPlaylistId, variants });
app.use((err, req, res, next) => {
    if (res.headersSent) return next(err);
    res.status(err.status || 500).json({ code: 1, msg: '请求无法处理' });
});
const server = http.createServer(app);
installRooms(server, validPlaylistId);
if (require.main === module) server.listen(PORT, process.env.HOST || '0.0.0.0', () => {
    console.log('caih listening on port ' + server.address().port);
});
module.exports = server;
