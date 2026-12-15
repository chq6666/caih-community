'use strict';

function installRoom({ playlistId, toast, copyText }) {
  const byId = id => document.getElementById(id);
  const modal = byId('listenModal');
  const nick = byId('ltUserId'), code = byId('ltRoomInput');
  const log = byId('chatLog'), draft = byId('chatInput');
  const session = uniqueKey();
  const lt = {
    ws: null, room: '', user: localStorage.getItem('lt_userId') || '', controller: '', users: [],
    pending: new Map(), history: [], unread: 0, connected: false, modern: false,
    revision: 0, rtt: 0, offset: null, best: Infinity, lastPong: 0, retries: 0
  };
  let timer, connectTimer, ping, pushTimer, lastSeek = -10000, latest, applying = 0, inFlight = false;
  nick.value = lt.user;
  const transport = byId('ltTransport');
  function transportState() {
    byId('ltTitle').textContent = byId('songPickerName').textContent;
    byId('ltPlayState').textContent = byId('audioStatus').textContent;
    transport.textContent = sound && shouldAutoplay ? '暂停' : '播放';
    transport.disabled = pauseButton.disabled;
  }
  const changes = new MutationObserver(transportState);
  for (const el of [byId('songPickerName'), byId('audioStatus'), pauseButton]) {
    changes.observe(el, { childList: true, attributeFilter: ['disabled'] });
  }
  transport.onclick = () => {
    // Browser autoplay policy can call for a gesture after joining. Authorize locally
    // without dragging the room backwards to this listener's buffered position.
    if (sound && !shouldAutoplay && latest?.playing && sound.paused && !sound.error) {
      if (!latest.loading) moveTo(target(latest));
      return requestPlay();
    }
    pauseButton.click();
  };
  function open() {
    modal.classList.add('open');
    document.body.style.overflow = 'hidden';
    lt.unread = 0;
    render();
    log.scrollTop = log.scrollHeight;
  }
  function close() {
    modal.classList.remove('open');
    document.body.style.overflow = '';
  }
  byId('listenTogetherButton').onclick = open;
  byId('listenModalClose').onclick = close;
  modal.onclick = e => { if (e.target === modal) close(); };
  document.addEventListener('keydown', e => { if (e.key === 'Escape' && modal.classList.contains('open')) close(); });

  function status() {
    byId('ltStatus').textContent = !lt.connected ? '连接中断 · 正在重连' :
      !lt.modern ? '旧服务器 · 暂不支持聊天' : lt.rtt ? '已连接 · ' + lt.rtt + ' ms' : '正在校时';
  }
  function render() {
    byId('listenSetup').style.display = lt.room ? 'none' : '';
    byId('listenRoom').style.display = lt.room ? '' : 'none';
    byId('listenTogetherButton').textContent = lt.unread ? '一起听 · ' + lt.unread : '一起听';
    byId('listenTogetherButton').classList.toggle('active', !!lt.room);
    byId('ltCreateBtn').disabled = byId('ltJoinBtn').disabled = !!lt.ws;
    if (!lt.room) return;
    status();
    transportState();
    byId('ltRoomCode').textContent = lt.room;
    byId('ltUserCount').textContent = lt.users.length + ' 人';
    byId('chatForm').hidden = !lt.modern;
    byId('ltUserList').replaceChildren(...lt.users.map(member => {
      const li = document.createElement('li');
      li.className = 'lt-user' + (member.id === lt.user ? ' me' : '');
      const name = document.createElement('span');
      name.className = 'lt-user-name';
      name.textContent = member.id + (member.id === lt.user ? '（我）' : '');
      li.append(name);
      if (member.isHost) {
        const tag = document.createElement('span');
        tag.className = 'lt-user-tag';
        tag.textContent = '房主';
        li.append(tag);
      }
      return li;
    }));
  }
  function renderChat(force = false) {
    const bottom = force || log.scrollHeight - log.scrollTop - log.clientHeight < 48;
    const entries = [...lt.history, ...lt.pending.values()];
    log.replaceChildren();
    if (!entries.length) {
      const hint = document.createElement('p');
      hint.className = 'chat-empty';
      hint.textContent = '聊聊正在听的这首歌吧';
      log.append(hint);
    }
    for (const item of entries) {
      const line = document.createElement('div');
      line.className = 'chat-line' + (item.userId === lt.user ? ' own' : '');
      const header = document.createElement('small');
      const time = new Date(item.ts).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' });
      header.textContent = (item.userId === lt.user ? '我' : item.userId) + ' · ' +
        (item.id ? time : item.failed ? '发送失败' : '等待发送');
      const bubble = document.createElement('div');
      bubble.textContent = item.text;
      line.append(header, bubble);
      if (item.failed) {
        const retry = document.createElement('button');
        retry.textContent = '重新发送';
        retry.className = 'lt-btn';
        retry.onclick = () => { item.failed = false; sendChat(item); renderChat(true); };
        line.append(retry);
      }
      log.append(line);
    }
    if (bottom) log.scrollTop = log.scrollHeight;
  }
  function accept(item, initial) {
    if (!item.id || lt.history.some(m => m.id === item.id)) return;
    if (item.userId === lt.user) lt.pending.delete(item.clientId);
    lt.history.push(item);
    lt.history = lt.history.slice(-100);
    if (!initial && item.userId !== lt.user && !modal.classList.contains('open')) lt.unread++;
  }
  function send(data) {
    if (lt.ws?.readyState === WebSocket.OPEN) lt.ws.send(JSON.stringify(data));
  }
  function sendChat(item) {
    if (lt.connected) send({ type: 'chat', text: item.text, clientId: item.clientId });
  }
  byId('chatForm').onsubmit = event => {
    event.preventDefault();
    const text = draft.value.trim();
    if (!text || !lt.room || !lt.modern) return;
    if (lt.pending.size >= 20) return toast('请等待消息发送完成');
    const item = { text, clientId: uniqueKey(), userId: lt.user, ts: Date.now() };
    lt.pending.set(item.clientId, item);
    sendChat(item);
    draft.value = '';
    renderChat(true);
    draft.focus();
  };

  function heartbeat() {
    if (performance.now() - lt.lastPong > 18500) return reconnect(lt.ws);
    send({ type: 'ping', sent: Math.round(performance.now()) });
    publish(true);
  }
  function reconnect(ws) {
    if (!ws || ws !== lt.ws) return;
    clearInterval(ping);
    clearTimeout(connectTimer);
    clearTimeout(pushTimer);
    pushTimer = null;
    inFlight = false;
    lt.ws = null;
    lt.connected = false;
    ws.close();
    render();
    if (!lt.room) return toast('无法连接房间，请重试');
    clearTimeout(timer);
    timer = setTimeout(() => connect(lt.room), 800 * 2 ** Math.min(4, lt.retries++) + Math.random() * 350);
  }
  function leave() {
    clearTimeout(timer);
    clearTimeout(connectTimer);
    clearTimeout(pushTimer);
    pushTimer = null;
    inFlight = false;
    clearInterval(ping);
    const ws = lt.ws;
    lt.ws = null;
    ws?.close();
    lt.connected = false;
    lt.room = '';
    lt.history = [];
    lt.pending.clear();
    lt.unread = 0;
    draft.value = '';
    latest = null;
    applying++;
    setSpeed();
    renderChat();
    render();
  }
  function connect(roomId) {
    if (lt.ws) return;
    const ws = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/listen');
    lt.ws = ws;
    render();
    connectTimer = setTimeout(() => reconnect(ws), 12000);
    ws.onopen = () => { if (lt.ws === ws) send({ type: 'join', userId: lt.user, roomId, session }); };
    ws.onclose = () => reconnect(ws);
    ws.onmessage = event => {
      if (ws !== lt.ws) return;
      let msg;
      try { msg = JSON.parse(event.data); } catch { return; }
      if (msg.type === 'joined') {
        const initial = !lt.room;
        clearTimeout(connectTimer);
        lt.connected = true;
        lt.modern = msg.protocol >= 2;
        lt.retries = 0;
        lt.room = msg.roomId;
        lt.user = nick.value = msg.userId;
        lt.controller = msg.controller || msg.hostId;
        localStorage.setItem('lt_userId', lt.user);
        lt.users = msg.users || [];
        lt.revision = msg.state?.revision || 0;
        lt.rtt = 0;
        lt.best = Infinity;
        lt.lastPong = performance.now();
        lt.offset = (msg.serverTime || Date.now()) - lt.lastPong;
        inFlight = false;
        for (const item of msg.history || []) accept(item, initial);
        for (const item of lt.pending.values()) {
          item.userId = lt.user;
          if (!item.failed) sendChat(item);
        }
        render();
        renderChat(true);
        if (msg.state) applyRemote({ ...msg.state, pulse: false });
        else if (lt.controller === lt.user && sound) publish(false);
        send({ type: 'ping', sent: Math.round(performance.now()) });
        ping = setInterval(heartbeat, 6000);
        if (initial) toast('已加入房间 ' + lt.room);
      } else if (msg.type === 'pong') {
        lt.lastPong = performance.now();
        const rtt = Math.round(lt.lastPong - msg.sent);
        if (msg.serverTime && rtt >= 0 && rtt <= 8000) {
          lt.rtt = rtt;
          if (rtt <= lt.best * 2 + 80) {
            const estimate = msg.serverTime - lt.lastPong + rtt / 2;
            lt.offset = lt.best === Infinity ? estimate : lt.offset + (estimate - lt.offset) / 4;
            lt.best = Math.min(lt.best, rtt);
          } else lt.best += 40;
          status();
        }
      } else if (msg.type === 'users') {
        lt.users = msg.users || [];
        lt.controller = msg.controller || msg.hostId;
        render();
      } else if (msg.type === 'synced') {
        lt.revision = Math.max(lt.revision, msg.revision);
        lt.controller = msg.controller;
        inFlight = false;
        if (msg.loading) publish(true);
      } else if (msg.type === 'sync' && msg.state) {
        const s = msg.state;
        if (s.revision && s.revision <= lt.revision || s.pulse && (inFlight || pushTimer)) return;
        lt.revision = s.revision || 0;
        lt.controller = msg.controller;
        applyRemote(s);
      } else if (msg.type === 'chat') {
        accept(msg, false);
        render();
        renderChat();
      } else if (msg.type === 'chat-error') {
        const item = lt.pending.get(msg.clientId);
        if (item) item.failed = true;
        renderChat();
        toast(msg.message);
      } else if (msg.type === 'error') {
        leave();
        toast(msg.message);
      }
    };
  }
  const fileName = li => decodeURIComponent(li.dataset.src.split('/').pop());
  function command() {
    latest = null;
    applying++;
    setSpeed();
    if (!lt.connected) return;
    clearTimeout(pushTimer);
    pushTimer = setTimeout(() => { pushTimer = null; publish(false); }, 120);
  }
  function publish(pulse) {
    if (!lt.connected || !sound || !playlistId()) return;
    if (pulse && (!lt.modern || inFlight || pushTimer || lt.controller !== lt.user ||
        sound.readyState < 3 || sound.paused || sound.seeking)) return;
    const li = currentPlaylistItems()[currentIndex];
    if (!li || li.dataset.src !== sound.dataset.src) return;
    if (!pulse && lt.modern) inFlight = true;
    send({ type: 'sync', pulse, base: lt.revision, transitMs: Math.min(lt.rtt / 2, 1000),
      state: { playlistId: playlistId(), index: currentIndex, song: fileName(li),
        time: sound.currentTime || 0, playing: shouldAutoplay, rate: playbackRate, explicit: true,
        loading: shouldAutoplay && (sound.readyState < 3 || sound.seeking || sound.paused) } });
  }
  function target(s) {
    const elapsed = (performance.now() + lt.offset - s.ts) / 1000;
    return Math.max(0, s.time + (s.playing && !s.loading ? Math.max(0, Math.min(s.explicit ? 120 : 15, elapsed)) * s.rate : 0));
  }
  function applyRemote(s, refreshed = false) {
    if (!s || !lt.room) return;
    const ticket = ++applying;
    const started = latest?.loading && s.pulse && !s.loading;
    latest = s;
    const refresh = () => loadPlaylist(s.playlistId, () => {
      if (applying === ticket && lt.room) applyRemote(s, true);
    });
    if (s.playlistId && s.playlistId !== playlistId()) return refresh();
    const items = Array.from(currentPlaylistItems());
    const index = s.song ? items.findIndex(li => fileName(li) === s.song) : s.index;
    if (!items[index]) {
      if (!refreshed && s.playlistId) return refresh();
      return toast('当前歌单里找不到这首歌');
    }
    const same = sound?.dataset.src === items[index].dataset.src;
    if (!s.explicit && !s.playing && s.time < 1) {
      if (same && !sound.paused && sound.currentTime >= 1) return;
      s = { ...s, playing: true, ts: performance.now() + lt.offset };
    }
    if (s.rate >= 0.5 && s.rate <= 2 && s.rate !== playbackRate) {
      playbackRate = s.rate;
      playbackRateSelector.value = playbackRate;
      byId('speedValue').textContent = playbackRate + 'x';
      setSpeed();
    }
    if (!same) {
      lastSeek = performance.now();
      return playSong(index, { autoplay: s.playing, remote: true, startAt: () => target(s) });
    }
    if (!sound.readyState) {
      seekOnLoad = () => target(s);
      if (s.playing !== shouldAutoplay) changePlayback(s.playing);
      return;
    }
    if (s.pulse && (sound.readyState < 3 || sound.seeking || !shouldAutoplay ||
        (!started && performance.now() - lastSeek < 4000))) return;
    const desired = target(s);
    const drift = desired - sound.currentTime;
    const tolerance = 0.15 + Math.min(1200, lt.rtt) / 4000;
    const threshold = (!s.playing || sound.paused) ? 0.18 : s.pulse && !started ? 1.5 : 0.65;
    if (Math.abs(drift) > threshold) {
      lastSeek = performance.now();
      setSpeed();
      moveTo(desired);
    } else if (s.playing && Math.abs(drift) > tolerance) {
      setSpeed(1 + Math.max(-0.025, Math.min(0.025, drift / 7)));
    } else if (rateReset) setSpeed();
    if (s.playing !== shouldAutoplay || s.playing === sound.paused) changePlayback(s.playing);
  }
  function enter(room) {
    lt.user = nick.value.trim();
    connect(room);
  }
  byId('ltCreateBtn').onclick = () => enter('');
  byId('ltJoinBtn').onclick = () => {
    const raw = code.value.trim();
    const id = (raw.match(/[?&]room=([a-z0-9]{4,8})(?=$|[&#\s])/i)?.[1] || raw).toUpperCase();
    if (!/^[A-Z0-9]{4,8}$/.test(id)) return toast('请输入房间码或邀请链接');
    code.value = id;
    enter(id);
  };
  code.onkeydown = e => { if (e.key === 'Enter') byId('ltJoinBtn').click(); };
  byId('ltLeave').onclick = () => { leave(); toast('已离开房间'); };
  byId('ltCopyInvite').onclick = async () => {
    const url = new URL('./', location.href);
    url.searchParams.set('room', lt.room);
    if (playlistId()) url.searchParams.set('p', playlistId());
    toast(await copyText(url.href) ? '邀请链接已复制' : '复制失败，请复制房间码');
  };
  return { command, open, code, canAdvance: () => !lt.connected || !lt.modern || lt.controller === lt.user,
    ready() {
      if (!lt.connected) return;
      if (lt.controller === lt.user) publish(true);
      else if (latest && !latest.loading && latest.playing && !sound.seeking) applyRemote({ ...latest, pulse: true });
    }
  };
}
