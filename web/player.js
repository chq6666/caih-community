'use strict';
// Keep the browser's Range-capable streaming decoder. Connect its media element to
// Web Audio only when an effect is selected. No fetch/decode of the entire track.
const streamChoice = document.getElementById('streamChoice');
streamChoice.value = localStorage.getItem('streamChoice') || 'auto';
if (!streamChoice.value) streamChoice.value = 'auto';
function showSettingsSummary() {
  document.getElementById('playSummary').textContent = document.getElementById('speedValue').textContent +
    ' · ' + streamChoice.selectedOptions[0].textContent;
}
streamChoice.onchange = () => { localStorage.setItem('streamChoice', streamChoice.value); showSettingsSummary(); };
new MutationObserver(showSettingsSummary).observe(document.getElementById('speedValue'), {childList: true});
showSettingsSummary();
const audioStatus = document.getElementById('audioStatus');
let roomPlayback = null;
let seekOnLoad = null;
let rateReset, retryTimer, slowUntil = 0;
let fxInput, fxSource, toneFilters;
const toneChoice = document.getElementById('toneChoice');
const toneMix = document.getElementById('toneMix');
const profiles = {
  pop: [3.8, -1.3, 2, 2.6], vocal: [-1, -0.7, 3.6, 0.7],
  punch: [6, -1.5, 1.1, 1.8], air: [0.6, -1, 0.6, 4.2],
  original: [0, 0, 0, 0], room: [0, 0, 0, 0]
};
toneChoice.value = localStorage.getItem('toneChoice') || 'original';
toneMix.value = localStorage.getItem('toneMix') || '75';
function applyProfile() {
  const name = toneChoice.value;
  const mix = Number(toneMix.value) / 100;
  document.getElementById('toneValue').textContent = toneMix.value + '%';
  toneMix.disabled = name === 'original';
  document.getElementById('effectsButton').classList.toggle('active', name !== 'original');
  if (!fxReady && (name === 'original' || !sound)) return;
  try {
    if (!fxCtx) fxCtx = new (window.AudioContext || window.webkitAudioContext)();
    setupEffectChain();
    if (!fxSource && sound) {
      fxSource = fxCtx.createMediaElementSource(sound);
      fxSource.connect(fxInput);
    }
    if (fxCtx.state === 'suspended') fxCtx.resume().catch(() => {});
    const values = profiles[name] || profiles.original;
    const time = fxCtx.currentTime;
    const headroom = Math.max(...values, 0) * mix;
    fxInput.gain.setTargetAtTime(Math.pow(10, -headroom / 20), time, 0.025);
    toneFilters.forEach((filter, i) => filter.gain.setTargetAtTime(values[i] * mix, time, 0.025));
    const wet = name === 'room' ? mix : 0;
    fxWetGain.gain.setTargetAtTime(wet * 0.48, time, 0.06);
    fxDryGain.gain.setTargetAtTime(1 - wet * 0.30, time, 0.06);
  } catch {
    audioStatus.textContent = '此浏览器暂不支持音效';
  }
}
function configureTone() {
  toneChoice.onchange = () => { localStorage.setItem('toneChoice', toneChoice.value); applyProfile(); };
  toneMix.oninput = () => { localStorage.setItem('toneMix', toneMix.value); applyProfile(); };
  applyProfile();
}
function toggleEffects() {
  const panel = document.getElementById('tonePanel');
  panel.hidden = !panel.hidden;
  effectsButton.setAttribute('aria-expanded', String(!panel.hidden));
}
function uniqueKey() {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2, '0')).join('');
}
function streamAddress(item) {
  const src = item.dataset.src;
  const network = navigator.connection;
  const slow = network?.saveData || ['slow-2g', '2g', '3g'].includes(network?.effectiveType) || Date.now() < slowUntil;
  const mode = streamChoice.value === 'auto' && slow ? 'lite' : streamChoice.value;
  if (mode === 'original' || !item.dataset.tags) return src;
  const url = new URL(src, location.origin);
  url.searchParams.set('stream', mode);
  url.searchParams.set('sid', uniqueKey());
  return url.href;
}
// HEAD is only a server-side cache hint. A later decoder gets a fresh sid so
// the hint's timeout can never lock it to an original-file response.
let hintAfter = 0;
const hints = new Map();
function prime(item) {
  const now = performance.now();
  if (!item?.dataset.tags || streamChoice.value === 'original' || now < hintAfter ||
      (roomPlayback && !roomPlayback.canAdvance()) || !navigator.onLine) return;
  const url = new URL(streamAddress(item));
  if (url.origin !== location.origin || !url.searchParams.has('stream')) return;
  const key = url.pathname + '|' + url.searchParams.get('stream');
  if ((hints.get(key) || 0) > now) return;
  hints.set(key, now + 600000);
  if (hints.size > 24) hints.delete(hints.keys().next().value);
  hintAfter = now + 15000;
  const timeout = new AbortController();
  const timer = setTimeout(() => timeout.abort(), 12000);
  fetch(url, { method:'HEAD', redirect:'error', cache:'no-store', headers:{'X-Caih-Hint':'1'}, signal:timeout.signal })
    .catch(() => {}).finally(() => clearTimeout(timer));
}
function primeSelection(first) {
  if (!first) return;
  setTimeout(() => {
    if (!sound && currentPlaylistItems()[currentIndex] === first && !document.hidden) prime(first);
  }, 1600);
}
function stopCurrentSoundSafely() {
  cancelAnimationFrame(animationFrameId);
  clearTimeout(retryTimer);
  clearTimeout(rateReset);
  seekOnLoad = null;
  if (!sound) return;
  if (fxSource) { fxSource.disconnect(); fxSource = null; }
  const old = sound;
  sound = null;
  old.pause();
  old.removeAttribute('src');
  old.load();
}
function setSpeed(factor = 1) {
  clearTimeout(rateReset);
  if (!sound) return;
  // Playback speed chosen by the user stays independent of sync correction.
  sound.preservesPitch = factor !== 1 && playbackRate === 1;
  sound.defaultPlaybackRate = playbackRate;
  sound.playbackRate = Math.max(0.5, Math.min(2, playbackRate * factor));
  if (factor !== 1) rateReset = setTimeout(() => setSpeed(), 6500);
}
function moveTo(time) {
  if (!sound || !Number.isFinite(time)) return;
  if (!sound.readyState) { seekOnLoad = () => time; return; }
  const max = Number.isFinite(sound.duration) ? Math.max(0, sound.duration - 0.12) : time;
  sound.currentTime = Math.max(0, Math.min(max, time));
  updatePositionState();
}
function requestPlay() {
  const audio = sound;
  if (!audio) return;
  if (fxCtx?.state === 'suspended') fxCtx.resume().catch(() => {});
  shouldAutoplay = true;
  pauseButton.textContent = '暂停';
  audio.play().catch(error => {
    if (audio !== sound || error.name === 'AbortError') return;
    if (error.name === 'NotAllowedError') {
      audioStatus.textContent = '点击播放以允许此网页出声';
      shouldAutoplay = false;
      pauseButton.textContent = '播放';
    }
  });
}
function changePlayback(play) {
  if (!sound) { if (play) playSong(currentIndex, { autoplay: true }); return; }
  shouldAutoplay = play;
  if (play) requestPlay();
  else {
    sound.pause();
    pauseButton.textContent = '播放';
    audioStatus.textContent = '已暂停';
  }
}
function playSong(index, { autoplay = true, fromHistory = false, remote = false, startAt = null, retry = 0 } = {}) {
  const item = currentPlaylistItems()[index];
  if (!item) return;
  stopCurrentSoundSafely();
  if (!fromHistory && playHistory.at(-1) !== index) playHistory.push(index);
  currentIndex = index;
  markPlayingByIndex(index);
  if (songModal.classList.contains('open')) rebuildModalList(modalSearchInput.value);
  const audio = sound = new Audio();
  audio.preload = 'auto';
  audio.dataset.src = item.dataset.src;
  shouldAutoplay = autoplay;
  seekOnLoad = startAt;
  audioStatus.textContent = retry ? '网络不稳，正在恢复播放…' : '正在加载…';
  const on = (event, fn) => audio.addEventListener(event, () => { if (sound === audio) fn(); });
  const recover = () => {
    if (sound !== audio || !shouldAutoplay || !audio.paused && audio.readyState >= 3) return;
    if (retry >= 2) {
      audioStatus.textContent = '暂时无法播放，请重试';
      pauseButton.textContent = '播放';
      shouldAutoplay = false;
      return;
    }
    const pos = audio.currentTime;
    slowUntil = Date.now() + 600000;
    playSong(currentIndex, { autoplay: true, remote: true, fromHistory: true, retry: retry + 1,
      startAt: seekOnLoad || (() => pos) });
  };
  on('loadedmetadata', () => {
    if (seekOnLoad) {
      const start = seekOnLoad();
      seekOnLoad = null;
      if (Math.abs(start - audio.currentTime) > 0.08) moveTo(start);
    }
    if ('mediaSession' in navigator && window.MediaMetadata) {
      navigator.mediaSession.metadata = new MediaMetadata({ title: item.textContent.trim(), album: document.title });
    }
    updateProgressBar();
    if (!shouldAutoplay) { audioStatus.textContent = '已暂停'; pauseButton.textContent = '播放'; }
  });
  on('playing', () => {
    clearTimeout(retryTimer);
    audioStatus.textContent = '正在播放';
    pauseButton.textContent = '暂停';
    if ('mediaSession' in navigator) navigator.mediaSession.playbackState = 'playing';
    updateProgressBar();
    roomPlayback?.ready();
  });
  on('timeupdate', () => {
    if (!shouldAutoplay || isLoop || isShuffle || audio.currentTime < 8 ||
        audio.paused || audio.seeking || audio.readyState < 3 || !Number.isFinite(audio.duration)) return;
    const remaining = (audio.duration - audio.currentTime) / playbackRate;
    const items = currentPlaylistItems();
    if (remaining >= 4 && remaining <= 45 && items.length > 1) prime(items[(currentIndex + 1) % items.length]);
  });
  on('pause', () => {
    if ('mediaSession' in navigator) navigator.mediaSession.playbackState = 'paused';
    pauseButton.textContent = '播放';
    updateProgressBar();
  });
  on('waiting', () => {
    if (!shouldAutoplay) return;
    audioStatus.textContent = '正在缓冲…';
    clearTimeout(retryTimer);
    retryTimer = setTimeout(recover, 12000);
  });
  on('error', () => {
    clearTimeout(retryTimer);
    if (shouldAutoplay) retryTimer = setTimeout(recover, 1400);
    else audioStatus.textContent = '加载失败';
  });
  on('ended', () => {
    if (roomPlayback && !roomPlayback.canAdvance()) return;
    if (isLoop) playSong(currentIndex);
    else nextSong();
  });
  setSpeed();
  applyProfile();
  audio.src = streamAddress(item);
  if (autoplay) requestPlay();
  if (!remote) roomPlayback?.command();
  if (!retry) loadAudioMetadata(item.dataset.src, !!item.dataset.tags);
}
