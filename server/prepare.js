'use strict';
const fs = require('node:fs');
const path = require('node:path');
const { createVariants, MIME } = require('./audio');
const root = path.resolve(process.env.MUSIC_ROOT || path.join(__dirname, '..'));
require('./settings').configure(root);
const variants = createVariants(root);
async function prepare() {
    let count = 0, fallback = 0;
    const rates = new Set(['auto','lite'].map(variants.defaultRate));
    for (const entry of fs.readdirSync(root, { withFileTypes: true })) {
        if (!entry.isDirectory() || !/^(music\d*|yh.+)$/.test(entry.name)) continue;
        const dir = path.join(root, entry.name);
        for (const file of fs.readdirSync(dir, { withFileTypes: true })) {
            if (!file.isFile() || file.name.startsWith('.') || !MIME[path.extname(file.name).toLowerCase()]) continue;
            const full = path.join(dir, file.name);
            const stat = fs.statSync(full);
            for (const rate of rates) {
                await variants.prepare(full, stat, rate);
                if (variants.cached(full, stat, rate)) count++;
                else fallback++;
            }
        }
    }
    console.log('准备码率 ' + [...rates].join('/') + ' kbps，副本就绪 ' + count + ' 个，暂未生成 ' + fallback + ' 个');
}
prepare().catch(err => { console.error(err); process.exitCode = 1; });
