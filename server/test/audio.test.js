'use strict';
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { byteRange, Bandwidth } = require('../audio');
const { pipeline } = require('node:stream/promises');
test('suffix ranges, retries and invalid seeks', () => {
    assert.deepEqual(byteRange('bytes=1-5000', 10), { start: 1, end: 9 });
    assert.deepEqual(byteRange('bytes=-2', 10), { start: 8, end: 9 });
    assert.deepEqual(byteRange('bytes=2-', 10), { start: 2, end: 9 });
    assert.equal(byteRange('bytes=0-0', 0), false);
    assert.equal(byteRange('bytes=20-30', 10), false);
    assert.equal(byteRange('bytes=-0', 10), false);
    assert.equal(byteRange('bytes=1-2,4-6', 10), false);
});
test('two concurrent listeners share 256 kbit/s with bounded startup burst', async t => {
    const budget = new Bandwidth(256);
    const received = [0, 0];
    let gap = 0;
    const start = performance.now();
    await Promise.all([0, 1].map(i => pipeline([Buffer.alloc(20000)], budget.limit.bind(budget),
        async chunks => {
            for await (const chunk of chunks) {
                received[i] += chunk.length;
                gap = Math.max(gap, Math.abs(received[0] - received[1]));
            }
        })));
    const elapsed = performance.now() - start;
    t.diagnostic('40000 bytes in ' + elapsed.toFixed(0) + ' ms, largest lead ' + gap + ' bytes');
    assert.equal(received[0], 20000);
    assert.equal(received[1], 20000);
    assert.ok(gap <= 2 * budget.quantum);
    assert.ok(elapsed > 1100 && elapsed < 3000);
});
