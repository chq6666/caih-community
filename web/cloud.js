'use strict';

function installCloud({ playlistId, toast }) {
  const byId = id => document.getElementById(id);
  const dialog = byId('cloudDialog'), status = byId('cloudStatus'), submit = byId('cloudSubmit');
  const target = byId('cloudTarget'), quality = byId('cloudQuality');
  const results = byId('cloudResults'), provider = byId('cloudProvider');
  let choices = [], currentCatalog, searchTicket = 0;
  function selectSource() {
    const source = choices.find(item => item.id === provider.value);
    if (source?.catalog !== currentCatalog) {
      ++searchTicket;
      currentCatalog = source?.catalog;
      results.replaceChildren();
      selected = null;
    }
    const previous = quality.value;
    const labels = { standard: '可用音质', '128k': '标准 · 128k', '320k': '极高 · 320k',
      flac: '无损 · FLAC', flac24bit: 'Hi-Res · 24 bit' };
    quality.replaceChildren(...(source?.qualities || []).map(q => new Option(labels[q] || q, q)));
    if (source?.qualities.includes(previous)) quality.value = previous;
    else if (source?.qualities.includes('320k')) quality.value = '320k';
    if (source) localStorage.setItem('cloudSource', source.id);
    byId('cloudFind').disabled = !source;
    byId('cloudSource').textContent = source?.id === 'auto' ? '同一音质最多尝试三条线路，提交后可关闭网页。' :
      source ? '由服务器下载，实际音质由音源决定。提交后可关闭网页。' : '暂无可用音源';
    update();
  }
  provider.onchange = selectSource;
  const chooser = byId('playlistSelect');
  const aliases = new Map([...chooser.options].map(o => [o.value, o.text]));
  let selected, active = localStorage.getItem('cloudJob'), retries = 0;
  async function call(path, data) {
    const res = await fetch(path, data ? { method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(data), signal: AbortSignal.timeout(25000) } : { signal: AbortSignal.timeout(25000) });
    const json = await res.json();
    if (json.code !== 0) throw Object.assign(Error(json.msg), { rejected: res.status === 400 });
    return json;
  }
  function update() {
    submit.disabled = !selected || !!active || !provider.value || !quality.value || !target.value;
    submit.textContent = active ? '云端处理中…' : selected ? '添加到歌单' : '选择歌曲后添加';
    byId('cloudCancel').hidden = !active;
  }
  async function playlists() {
    const data = await call('/playlists');
    const current = playlistId() || localStorage.getItem('selectedPlaylist') || chooser.value;
    const writable = data.playlists.filter(p => p.kind === 'server');
    const option = p => new Option((aliases.get(p.id) || p.name) + ' · ' + p.songCount + ' 首', p.id);
    chooser.replaceChildren(...data.playlists.filter(p => p.isPublic).map(option));
    if ([...chooser.options].some(o => o.value === current)) chooser.value = current;
    const save = target.value || current;
    target.replaceChildren(...writable.map(option));
    if (writable.some(p => p.id === save)) target.value = save;
    update();
  }
  playlists().catch(() => {});
  byId('addMusic').onclick = async () => {
    dialog.showModal();
    const source = byId('cloudSource');
    provider.disabled = true;
    byId('cloudFind').disabled = true;
    submit.disabled = true;
    source.textContent = '正在连接云端…';
    try {
      const [list] = await Promise.all([call('/cloud/sources'), playlists()]);
      choices = list.sources;
      provider.replaceChildren(...choices.map(item => new Option(item.name, item.id)));
      const saved = localStorage.getItem('cloudSource');
      provider.value = choices.some(item => item.id === saved) ? saved : list.defaultSource;
      provider.disabled = choices.length < 2;
      selectSource();
    } catch (e) {
      choices = [];
      provider.replaceChildren();
      selectSource();
      source.textContent = '暂时无法加载音源，请稍后重新打开。';
    }
    update();
  };
  byId('cloudClose').onclick = () => dialog.close();
  byId('cloudForm').onsubmit = async event => {
    event.preventDefault();
    const q = byId('cloudQuery').value.trim();
    if (!q || !provider.value) return;
    const version = ++searchTicket;
    selected = null;
    update();
    results.textContent = '正在搜索…';
    byId('cloudFind').disabled = true;
    try {
      const { tracks } = await call('/cloud/search?' + new URLSearchParams({ q, source: provider.value }));
      if (version !== searchTicket) return;
      results.replaceChildren(...tracks.map(track => {
        const button = document.createElement('button');
        button.className = 'cloud-track';
        button.textContent = [track.name, track.artists].filter(Boolean).join(' · ');
        button.setAttribute('aria-pressed', 'false');
        button.onclick = () => {
          results.querySelector('[aria-pressed="true"]')?.setAttribute('aria-pressed', 'false');
          button.setAttribute('aria-pressed', 'true');
          selected = track;
          update();
        };
        return button;
      }));
      if (!tracks.length) results.textContent = '未找到歌曲';
    } catch (e) { if (version === searchTicket) results.textContent = e.message; }
    finally { if (version === searchTicket) byId('cloudFind').disabled = false; }
  };
  function finish(message) {
    status.textContent = message;
    active = null;
    localStorage.removeItem('cloudJob');
    update();
    if (!dialog.open) toast(message);
  }
  async function follow(id) {
    if (active !== id) return;
    try {
      const job = await call('/cloud/jobs/' + id);
      retries = 0;
      if (['done', 'cancelled'].includes(job.state)) {
        finish(job.log.at(-1) || '任务已取消');
        if (job.added && job.target === playlistId()) loadPlaylist(job.target, null, true);
        playlists().catch(() => {});
        return;
      }
      status.textContent = [job.sourceName, job.current || '排队中…'].filter(Boolean).join(' · ');
    } catch (e) {
      if (e.rejected) return finish(e.message);
      status.textContent = '网络不稳，正在确认云端进度…';
      retries++;
    }
    setTimeout(() => follow(id), Math.min(16000, 1400 * 2 ** retries));
  }
  submit.onclick = async () => {
    if (submit.disabled) return;
    active = uniqueKey();
    localStorage.setItem('cloudJob', active);
    update();
    const label = [selected.name, selected.artists].filter(Boolean).join(' - ');
    status.textContent = '正在提交…';
    try {
      await call('/cloud/jobs', { id: active, user: localStorage.getItem('lt_userId') || '听众' + active.slice(0, 8),
        target: target.value, quality: quality.value, source: provider.value, items: [{ id: selected.id, label }] });
    } catch (e) { if (e.rejected) return finish(e.message); }
    follow(active);
  };
  byId('cloudCancel').onclick = () => {
    if (active) call('/cloud/jobs/' + active + '/cancel', {}).catch(() => { status.textContent = '取消未确认，请重试'; });
  };
  if (active) follow(active);
}
