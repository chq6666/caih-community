'use strict';
const fs = require('node:fs');
const path = require('node:path');

function configure(root) {
    const read = file => JSON.parse(fs.readFileSync(file,'utf8').replace(/^\uFEFF/,''));
    const file = path.join(root,'.caih-config.json');
    const defaults = path.join(__dirname,'..','defaults.json');
    const config = { ...(fs.existsSync(defaults) ? read(defaults) : {}), ...(fs.existsSync(file) ? read(file) : {}) };
    for (const name of ['AUDIO_KBPS','AUTO_KBPS','LITE_KBPS','CPU_LIMIT_PERCENT','COMPRESSION_MODE','CACHE_MB','FFMPEG_PATH']) {
        if (config[name] !== undefined && !process.env[name]) process.env[name] = String(config[name]);
    }
    const sources = path.join(root,'sources.local.json');
    if (!process.env.MUSIC_SOURCES_FILE && fs.existsSync(sources)) process.env.MUSIC_SOURCES_FILE = sources;
}
module.exports = { configure };
