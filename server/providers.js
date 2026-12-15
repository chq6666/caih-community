'use strict';
// Native adapters for public wy routes described by V261214. No third-party script is
// evaluated here. The only data sent to a resolver is a numeric song id and quality.
const standard = ['128k', '320k'];
const lossless = [...standard, 'flac'];
const extended = [...lossless, 'flac24bit'];
const definitions = Object.freeze({
    netease: { name: '网易云公开音频', qualities: ['standard'], host: 'music.163.com' },
    helloworld: { name: 'HelloWorld', qualities: extended, host: 'mcp.nianxinxz.com' },
    xingchen: { name: '星尘', qualities: standard, host: 'metingapi.nanorocky.top' },
    qixian: { name: '栖弦', qualities: lossless, host: 'api.bileizhen.top' },
    jiexiang: { name: '杰翔聚合', qualities: lossless, host: 'api.bugpk.com' },
    gd: { name: 'GD Studio', qualities: extended, host: 'music-api.gdstudio.xyz' },
    meting: { name: '屿溪 · Meting', qualities: standard, host: 'api.qijieya.cn' },
    suyin: { name: '溯音', qualities: ['standard'], host: 'oiapi.net' }
});
const bitrate = { '128k': 128, '320k': 320, flac: 740, flac24bit: 999 };
const levels = { '128k': 'standard', '320k': 'exhigh', flac: 'lossless', flac24bit: 'hires' };

async function resolve(type, id, quality, json) {
    if (!Number.isSafeInteger(id) || id <= 0 || !Object.hasOwn(definitions, type) ||
        !definitions[type].qualities.includes(quality)) return null;
    const base = 'https://' + definitions[type].host;
    const query = (path, fields) => base + path + '?' + new URLSearchParams(fields);
    const level = levels[quality];
    if (type === 'netease') return base + '/song/media/outer/url?id=' + id + '.mp3';
    if (type === 'helloworld') {
        const result = await json(query('/share/ceshi/wy.php', { id, level }));
        return Number(result?.code) === 200 ? result.url : null;
    }
    if (type === 'qixian') return query('/api/netease', { id, level });
    if (type === 'jiexiang') {
        const result = await json(query('/api/163_music', { type: 'json', ids: id, level }));
        return result?.url || result?.data?.url || result?.data?.[0]?.url;
    }
    if (type === 'meting' || type === 'xingchen') return query(type === 'meting' ? '/meting/' : '/', {
        server: 'netease', type: 'url', br: bitrate[quality], id
    });
    if (type === 'gd') {
        const result = await json(query('/api.php', { types: 'url', source: 'netease', id, br: bitrate[quality] }));
        return result?.url;
    }
    if (type === 'suyin') {
        const result = await json(query('/api/Music_163', { id }));
        const track = result?.data?.items?.[0] || result?.data?.[0] || result?.data;
        if (Number(result?.code) === 0) return track?.url;
    }
    return null;
}

module.exports = { definitions, resolve };
