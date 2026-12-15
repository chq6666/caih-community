'use strict';
const os = require('node:os');
const { performance } = require('node:perf_hooks');
const compression = require('compression');
const zlib = require('node:zlib');

// Windows loadavg() is always zero. Use the difference between two snapshots of
// accumulated CPU time, summed across logical processors, on every platform.
function cpuTotals() {
    let idle = 0, total = 0;
    for (const { times } of os.cpus()) {
        idle += times.idle;
        total += times.user + times.nice + times.sys + times.idle + times.irq;
    }
    return { idle, total };
}
function createCapacity({ mode = process.env.COMPRESSION_MODE || 'auto',
    limit = Number(process.env.CPU_LIMIT_PERCENT) || 75, read = cpuTotals,
    clock = () => performance.now() } = {}) {
    if (!['auto', 'always', 'off'].includes(mode)) throw new Error('COMPRESSION_MODE 必须为 auto、always 或 off');
    limit = Math.min(98, Math.max(15, limit));
    let sample = read(), last = clock(), load = null, busy = false;
    function available() {
        if (mode !== 'auto') return mode === 'always';
        const now = clock();
        if (now - last < 750) return !busy;
        const current = read();
        const elapsed = current.total - sample.total;
        if (elapsed > 0) {
            load = Math.min(100, Math.max(0, Math.round(100 - 100 * (current.idle - sample.idle) / elapsed)));
            // Hysteresis prevents starting a new encode every time load skims the boundary.
            busy = load >= (busy ? limit - 8 : limit);
        }
        sample = current;
        last = now;
        return !busy;
    }
    return { mode, available, status() {
        const accepting = available();
        return { mode, cpuPercent: load, cpuLimit: limit, accepting };
    } };
}
function installTextCompression(app, capacity) {
    const compress = compression({
        threshold: 768, level: 5,
        brotli: { params: { [zlib.constants.BROTLI_PARAM_QUALITY]: 4 } },
        filter(req, res) {
            return !req.headers.range && res.statusCode !== 206 &&
                compression.filter(req, res) && capacity.available();
        }
    });
    app.use((req, res, next) => {
        // Audio byte offsets must keep referring to the same representation.
        if (req.headers.range || /^\/(?:tags|video|music\d*|yh[^/]*)\//.test(req.path)) return next();
        res.vary('Accept-Encoding');
        return compress(req, res, next);
    });
}

function chooseBitrate({ mode, active, budget, standard = 112, lite = 80 }) {
    const preferred = mode === 'lite' ? lite : standard;
    if (!budget) return preferred;
    const share = budget * 0.78 / Math.max(1, active);
    if (share >= preferred) return preferred;
    // A few fixed rungs bound the number of representations stored per track.
    return [lite, 80, 64, 48].sort((a,b) => b-a).find(n => n <= preferred && n <= share) || 48;
}
module.exports = { createCapacity, installTextCompression, chooseBitrate };
