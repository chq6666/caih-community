'use strict';
// Optional online check for administrators. No audio is written to disk, no tokens/URLs in output.
const { createSources } = require('../server/sources');
const registry = createSources();
const query = process.argv[2] || '贝多芬 月光';
const preferred = process.argv[3];
async function check() {
    const sources = (await registry.list()).sources.filter(s => !registry.get(s.id).candidates);
    const songs = new Map();
    let count = 0;
    for (const info of sources) {
        const service = registry.get(info.id);
        try {
            if (!songs.has(info.catalog)) songs.set(info.catalog, (await service.search(query))[0]);
            const first = songs.get(info.catalog);
            if (!first) throw new Error('empty search');
            const selected = await service.lookup(first.id);
            const quality = info.qualities.includes(preferred) ? preferred : info.qualities[0];
            const response = await service.open(selected, quality, AbortSignal.timeout(18000));
            const reader = response.body.getReader();
            let prefix = Buffer.alloc(0);
            try {
                while (prefix.length < 16) {
                    const chunk = await reader.read();
                    if (chunk.done) break;
                    prefix = Buffer.concat([prefix, chunk.value.slice(0, 16)]);
                }
            } finally { await reader.cancel().catch(() => {}); }
            const valid = ['ID3', 'fLa'].includes(prefix.toString('ascii', 0, 3)) ||
                prefix.toString('ascii', 4, 8) === 'ftyp' || (prefix[0] === 255 && (prefix[1] & 224) === 224);
            const size = Number(response.headers.get('content-length')) || 0;
            const short = size > 0 && selected.durationMs > 60000 && size < selected.durationMs * 4;
            if (valid && !short) count++;
            console.log(info.id, quality, valid ? (short ? 'possible preview' : 'audio') : 'not audio',
                response.headers.get('content-type') || '-', size || 'unknown length');
        } catch (e) {
            console.log(info.id, 'unavailable:', e.cause?.code || e.name,
                e.message.startsWith('http') ? '' : e.message.slice(0, 100));
        }
    }
    console.log('Audio headers verified:', count, '/', sources.length);
    if (!count) process.exitCode = 1;
}
check().catch(() => { console.error('Cannot load source configuration.'); process.exitCode = 1; });
