'use strict';
const path = require('node:path');
const assert = require('node:assert/strict');
const { chromium } = require(path.resolve('build/web-test/node_modules/playwright-core'));
const url = 'http://127.0.0.1:31415/';
const room = process.argv[2];
const problems = [];
const hints = [];
async function test() {
  const browser = await chromium.launch({ channel: 'chrome', headless: true,
    args: ['--autoplay-policy=no-user-gesture-required', '--mute-audio'] });
  async function page(width) {
    const p = await browser.newPage({ viewport: { width, height: 870 }, locale: 'zh-CN' });
    p.setDefaultTimeout(9000);
    p.on('pageerror', err => { console.log(err.message); problems.push(err.message); });
    p.on('request', req => {
      if (req.headers()['x-caih-hint'] === '1') hints.push([width,req.method(),new URL(req.url()).pathname]);
    });
    p.on('console', m => { if (m.type() === 'error') console.log('console', m.text()); });
    // Isolated test client: simulate 180 ms in each direction, then sever
    // the actual socket while an outgoing message is still unacknowledged.
    if (width < 500) await p.addInitScript(() => {
      const Socket = window.WebSocket;
      window.WebSocket = class SlowSocket extends Socket {
        constructor(...args) {
          super(...args);
          window.fixtureSocket = this;
          window.fixtureJoins = (window.fixtureJoins || 0) + 1;
        }
        set onmessage(handler) {
          super.onmessage = event => {
            const extra = window.fixtureHoldAck && JSON.parse(event.data).type === 'chat' ? 2000 : 0;
            setTimeout(() => handler.call(this, event), 180 + extra);
          };
        }
        send(data) {
          setTimeout(() => { if (this.readyState === Socket.OPEN) super.send(data); }, 180);
        }
      };
    });
    await p.goto(url);
    await p.waitForFunction(() => document.getElementById('coverImg').naturalWidth > 0);
    await p.waitForSelector('#playlist li', { state: 'attached' });
    assert.ok(await p.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    return p;
  }
  try {
    const a = await page(1280);
    await a.screenshot({ path: 'build/player-wide.png', fullPage: true });
    const b = await page(390);
    await b.screenshot({ path: 'build/player-phone.png', fullPage: true });
    await a.click('#listenTogetherButton');
    await a.fill('#ltUserId', '浏览器甲');
    if (room) {
      await a.fill('#ltRoomInput', room);
      await a.click('#ltJoinBtn');
    } else await a.click('#ltCreateBtn');
    await a.waitForSelector('#ltRoomCode');
    const id = await a.innerText('#ltRoomCode');
    console.log('room', id);
    await b.click('#listenTogetherButton');
    await b.fill('#ltUserId', '浏览器乙');
    await b.fill('#ltRoomInput', url + '?room=' + id + '&p=music');
    await b.click('#ltJoinBtn');
    await b.waitForSelector('#ltRoomCode');
    const text = '一起听到了 <i>晚风</i> ' + Date.now();
    await a.fill('#chatInput', text);
    await a.press('#chatInput', 'Enter');
    await b.getByText(text, { exact: true }).waitFor();
    assert.equal(await b.locator('#chatLog i').count(), 0);
    await b.fill('#chatInput', '测试回复 🎶');
    await b.click('#chatForm button');
    await a.getByText('测试回复 🎶').last().waitFor();
    await b.screenshot({ path: 'build/room-phone.png' });
    console.log('chat ok', await a.innerText('#ltUserCount'));
    await a.click('#listenModalClose');
    await b.click('#listenModalClose');
    await a.click('#songPickerTrigger');
    await a.locator('.modal-song-item').nth(1).click();
    await a.waitForFunction(() => sound?.currentTime > .5 && !sound.paused);
    await b.waitForFunction(() => currentIndex === 1 && sound?.currentTime > .4 && !sound.paused);
    const position = async p => p.evaluate(() => ({ time: sound.currentTime, paused: sound.paused, index: currentIndex }));
    const distance = async () => {
      const [l,r] = await Promise.all([position(a), position(b)]);
      return Math.abs(l.time - r.time);
    };
    console.log('play', await position(a), await position(b));
    assert.ok(await distance() < 1.5, 'drift on initial buffering is too high');
    await a.click('#listenTogetherButton');
    await a.waitForFunction(() => document.getElementById('ltTransport').textContent === '暂停');
    assert.match(await a.innerText('#ltTitle'), /晚风/);
    await a.click('#ltTransport');
    await a.click('#listenModalClose');
    await b.waitForFunction(() => sound.paused);
    console.log('pause', await position(a), await position(b));
    assert.ok(await distance() < 0.35, 'paused positions differ');
    await a.locator('#progressBar').evaluate(el => { el.value = '35'; el.dispatchEvent(new Event('change')); });
    await b.waitForFunction(() => sound.paused && Math.abs(sound.currentTime - 21) < 1);
    await b.click('#pauseButton');
    await a.waitForFunction(() => sound.currentTime > 21 && !sound.paused);
    console.log('seek', await position(a), await position(b));
    await b.waitForFunction(() => sound.currentTime > 22 && !sound.paused);
    await a.waitForFunction(() => sound.currentTime > 30 && !sound.paused, undefined, { timeout: 20000 });
    console.log('settled', await distance());
    assert.ok(await distance() < 0.85, 'listeners did not converge after seek');
    await a.screenshot({ path:'build/playing-wide.png', fullPage:true });
    await b.click('#effectsButton');
    await b.selectOption('#toneChoice', 'punch');
    assert.ok(await b.evaluate(() => fxReady && fxSource && toneFilters.length === 4));
    await b.selectOption('#toneChoice', 'original');
    console.log('effects ok');
    await b.click('#listenTogetherButton');
    await a.click('#listenTogetherButton');
    await b.evaluate(() => { window.fixtureHoldAck = true; });
    const beforeDrop = '已送达但回执丢失 ' + Date.now();
    await b.fill('#chatInput', beforeDrop);
    await b.press('#chatInput', 'Enter');
    await a.getByText(beforeDrop, { exact: true }).waitFor();
    await b.evaluate(() => { window.fixtureSocket.close(4000, 'test interruption'); window.fixtureHoldAck = false; });
    await b.getByText('连接中断 · 正在重连', { exact:true }).waitFor();
    await b.fill('#chatInput', '断线时排队');
    await b.press('#chatInput', 'Enter');
    await b.getByText(/等待发送/).first().waitFor();
    await a.fill('#chatInput', '重连检查');
    await a.press('#chatInput', 'Enter');
    await b.getByText('重连检查', { exact: true }).last().waitFor({ timeout: 20000 });
    await a.getByText('断线时排队', { exact: true }).last().waitFor();
    await b.waitForFunction(() => !document.querySelector('#chatLog').textContent.includes('等待发送'));
    assert.equal(await a.getByText(beforeDrop, { exact: true }).count(), 1);
    assert.equal(await b.getByText(beforeDrop, { exact: true }).count(), 1);
    assert.ok(await b.evaluate(() => window.fixtureJoins >= 2));
    console.log('rejoined, replayed, deduplicated', await b.innerText('#ltStatus'), 'drift', await distance());
    await b.screenshot({ path: 'build/reconnect-phone.png' });
    await b.click('#ltLeave');
    await a.click('#ltLeave');
    await a.click('#listenModalClose');
    await a.click('details.playback-options summary');
    await a.selectOption('#streamChoice','lite');
    assert.match(await a.innerText('#playSummary'),/优先省流/);
    await a.click('#darkModeButton');
    await a.screenshot({ path:'build/dark-wide.png', fullPage:true });
    await a.click('#darkModeButton');
    await a.click('#addMusic');
    await a.waitForSelector('#cloudProvider option[value="first"]', { state: 'attached' });
    await a.selectOption('#cloudProvider', 'first');
    await a.fill('#cloudQuery', '测试');
    await a.click('#cloudFind');
    await a.locator('.cloud-track').first().click();
    await a.selectOption('#cloudProvider', 'second');
    assert.ok(await a.isDisabled('#cloudSubmit'));
    assert.equal(await a.locator('.cloud-track').count(), 0);
    assert.equal(await a.inputValue('#cloudQuality'), '320k');
    await a.click('#cloudClose');
    await a.click('#addMusic');
    await a.waitForFunction(() => !document.querySelector('#cloudProvider').disabled);
    assert.equal(await a.inputValue('#cloudProvider'), 'second');
    await a.fill('#cloudQuery', '晚霞');
    await a.click('#cloudFind');
    assert.match(await a.locator('.cloud-track').first().innerText(), /备用乐队/);
    await a.locator('.cloud-track').first().click();
    await a.click('#cloudSubmit');
    await a.waitForFunction(() => /已添加|已存在/.test(document.querySelector('#cloudStatus').textContent));
    console.log('cloud', await a.innerText('#cloudStatus'));
    await a.screenshot({ path: 'build/cloud-wide.png' });
    assert.ok(hints.length && hints.every(([,method]) => method === 'HEAD'), JSON.stringify(hints));
    console.log('HEAD-only preparation requests',hints.length);
    assert.deepEqual(problems, []);
  } finally { await browser.close(); }
}
test().catch(e => { console.error(e); process.exitCode = 1; });
