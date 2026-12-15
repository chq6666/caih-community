'use strict';
const WebSocket = require('ws');
const { randomInt } = require('node:crypto');

function installRooms(server, validPlaylist) {
    const rooms = new Map();
    const wss = new WebSocket.Server({ server, path: '/listen', maxPayload: 8192 });
    function send(ws, message) {
        if (ws.readyState !== WebSocket.OPEN) return;
        // A stale queue of transport controls is worse than reconnecting to the latest snapshot.
        if (ws.bufferedAmount > 128 * 1024) return ws.terminate();
        ws.send(JSON.stringify(message));
    }
    function broadcast(room, message, except) {
        for (const ws of room.members.values()) if (ws !== except) send(ws, message);
    }
    const roster = room => ({
        users: [...room.members.keys()].map(id => ({ id, isHost: room.hostId === id })),
        hostId: room.hostId, controller: room.controller
    });
    function leave(ws) {
        const room = ws.room;
        ws.room = null;
        if (!room || room.members.get(ws.user) !== ws) return;
        room.members.delete(ws.user);
        if (!room.members.size) {
            room.emptyAt = Date.now();
            return;
        }
        if (room.hostId === ws.user) {
            room.hostId = room.members.keys().next().value;
            broadcast(room, { type: 'host-changed', hostId: room.hostId });
        }
        if (room.controller === ws.user) room.controller = room.hostId;
        broadcast(room, { type: 'users', ...roster(room) });
    }
    function join(ws, msg) {
        let id = String(msg.roomId || '').trim().toUpperCase();
        let user = String(msg.userId || '').trim().replace(/[\x00-\x1f]/g, '').slice(0, 20) || '听众' + randomInt(1000, 10000);
        if (id && !rooms.has(id)) return send(ws, { type: 'error', message: '房间不存在或已过期' });
        leave(ws);
        if (!id) {
            if (rooms.size >= 512) return send(ws, { type: 'error', message: '房间繁忙，请稍后再试' });
            const alphabet = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
            do {
                id = Array.from({ length: 6 }, () => alphabet[randomInt(alphabet.length)]).join('');
            } while (rooms.has(id));
            rooms.set(id, { id, members: new Map(), state: null, revision: 0, history: [], receipts: new Map(), serial: 0 });
        }
        const room = rooms.get(id);
        ws.session = String(msg.session || '').slice(0, 64);
        const old = room.members.get(user);
        if (room.members.size >= 64 && !(ws.session && ws.session === old?.session))
            return send(ws, { type: 'error', message: '房间已满' });
        if (old) {
            if (ws.session && ws.session === old.session) {
                old.room = null;
                old.close(4001, 'reconnected');
            } else {
                const base = user.slice(0, 15);
                do { user = base + '-' + randomInt(1000, 10000); } while (room.members.has(user));
            }
        }
        if (!room.members.size) room.hostId = room.controller = user;
        ws.user = user;
        ws.room = room;
        room.members.set(user, ws);
        room.lastActive = Date.now();
        room.emptyAt = null;
        send(ws, { type: 'joined', protocol: 2, roomId: id, userId: user, ...roster(room),
            state: room.state, history: room.history, serverTime: Date.now() });
        broadcast(room, { type: 'users', ...roster(room) });
    }
    function chat(ws, msg) {
        const room = ws.room;
        const text = typeof msg.text === 'string' ? msg.text.trim().replace(/[\x00-\x09\x0b-\x1f]/g, '') : '';
        const clientId = String(msg.clientId || '');
        if (!text || text.length > 300 || !/^[\w-]{1,64}$/.test(clientId)) {
            return send(ws, { type: 'chat-error', clientId, message: '请输入 1 到 300 个字符' });
        }
        const receipt = ws.user + '\0' + clientId;
        const previous = room.receipts.get(receipt);
        if (previous) return send(ws, previous);
        const now = Date.now();
        ws.chats = ws.chats.filter(t => now - t < 5000);
        if (ws.chats.length >= 8) return send(ws, { type: 'chat-error', clientId, message: '发送太快，稍后重试' });
        ws.chats.push(now);
        const entry = { type: 'chat', id: ++room.serial, clientId, userId: ws.user, text, ts: now };
        // Message receipts outlive the short history. Replaying an unacknowledged send is idempotent.
        room.receipts.set(receipt, entry);
        if (room.receipts.size > 256) room.receipts.delete(room.receipts.keys().next().value);
        room.history.push(entry);
        if (room.history.length > 50) room.history.shift();
        room.lastActive = now;
        broadcast(room, entry); // The sender's echo acknowledges delivery.
    }
    function sync(ws, msg) {
        const room = ws.room;
        const s = msg.state;
        if (!s || !validPlaylist(s.playlistId) || !Number.isSafeInteger(s.index) || s.index < 0 ||
            s.index > 100000 || !Number.isFinite(s.time) || s.time < 0 || s.time > 86400 ||
            typeof s.playing !== 'boolean' || !Number.isFinite(s.rate) || s.rate < 0.5 || s.rate > 2) return;
        const pulse = msg.pulse === true;
        const now = Date.now();
        if (pulse) {
            // Only the most recent operator sends clock samples. A late sample must never undo a command.
            if (ws.user !== room.controller || msg.base !== room.revision || !room.state ||
                (room.state.song ? room.state.song !== s.song : room.state.index !== s.index) ||
                room.state.playlistId !== s.playlistId ||
                !s.playing || !room.state.playing || s.rate !== room.state.rate) return;
        }
        room.controller = ws.user;
        // Preserve the old time/ts fields for v1 clients. v2 clients supply a bounded uplink estimate.
        const transit = Number.isFinite(msg.transitMs) ? Math.min(1500, Math.max(0, msg.transitMs)) : 0;
        // A command can be sent before the first playable sample. Do not count
        // time spent waiting for the encoder, the network or the decoder as music.
        const loading = s.playing && !pulse && s.loading === true;
        room.state = { playlistId: s.playlistId, index: s.index, loading, time: s.time + (s.playing && !loading ? transit * s.rate / 1000 : 0),
            playing: s.playing, rate: s.rate, ts: now, revision: ++room.revision, explicit: s.explicit === true,
            song: typeof s.song === 'string' ? s.song.slice(0, 256) : '', pulse };
        room.lastActive = now;
        broadcast(room, { type: 'sync', state: room.state, controller: ws.user, serverTime: now }, ws);
        if (s.explicit) send(ws, { type: 'synced', loading, revision: room.revision, controller: ws.user });
    }
    wss.on('connection', ws => {
        ws.alive = true;
        ws.chats = [];
        ws.windowStart = Date.now();
        ws.frames = 0;
        ws.on('pong', () => { ws.alive = true; });
        ws.on('error', () => {});
        ws.on('close', () => leave(ws));
        ws.on('message', raw => {
            if (Date.now() - ws.windowStart >= 5000) { ws.frames = 0; ws.windowStart = Date.now(); }
            if (++ws.frames > 120) return ws.close(1008, 'too many messages');
            let m;
            try { m = JSON.parse(raw.toString()); } catch { return; }
            if (!m || typeof m !== 'object') return;
            if (m.type === 'join') join(ws, m);
            else if (m.type === 'ping') send(ws, { type: 'pong', sent: Number(m.sent), serverTime: Date.now() });
            else if (m.type === 'leave') { leave(ws); send(ws, { type: 'left' }); }
            else if (ws.room && m.type === 'sync') sync(ws, m);
            else if (ws.room && m.type === 'chat') chat(ws, m);
        });
    });
    const timer = setInterval(() => {
        for (const ws of wss.clients) {
            if (!ws.alive) { ws.terminate(); continue; }
            ws.alive = false;
            ws.ping();
        }
        for (const [id, room] of rooms) {
            if (room.emptyAt && Date.now() - room.emptyAt > 120000) rooms.delete(id);
            else if (Date.now() - room.lastActive > 43200000) {
                for (const ws of room.members.values()) ws.close();
                rooms.delete(id);
            }
        }
    }, 30000);
    timer.unref();
    server.on('close', () => clearInterval(timer));
    return wss;
}
module.exports = { installRooms };
