'use strict';
// Runs only when invoked by the server owner. No panel credentials are needed.
// Stop the old process before install or rollback. Start it again to use the new entry.
const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const { randomBytes, createHash } = require('node:crypto');
const assert = require('node:assert/strict');
const pkg = __dirname;
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const fileHash = file => sha(fs.readFileSync(file));
const name = 'ffmpeg-9.1-essentials_build';
const releaseHash = 'b9bbbb3acece000cbeec994f856649354e52c773807841e78908374b24d658fd';
const [mode, ...args] = process.argv.slice(2);
const matchSlot = content => content.toString('utf8').match(/^\/\/ caih-slot (\d{13}-[0-9a-f]{12})\r?\n/)?.[1];
function child(program, args, options = {}) {
    const result = spawnSync(program, args, { windowsHide:true, stdio:'inherit', timeout:90000, ...options });
    if (result.error) throw result.error;
    if (result.status !== 0) throw Error('检查或解压失败，请查看上面的提示');
}
function inside(file, root) {
    const rel = path.relative(root,file);
    return !rel || (rel !== '..' && !rel.startsWith('..'+path.sep) && !path.isAbsolute(rel));
}
function directory(file) {
    if (!fs.existsSync(file)) fs.mkdirSync(file);
    assert.ok(fs.lstatSync(file).isDirectory(), '目标不是普通目录，请检查 ' + file);
    return file;
}
function entryRoot(target) {
    if (!target || !path.isAbsolute(target)) throw Error('请输入现有音乐服务目录的绝对路径');
    const root = fs.realpathSync(target);
    assert.ok(!inside(root,pkg) && !inside(pkg,root) && root !== path.parse(root).root,
        '请把升级包解压到与现有服务目录相互独立的位置');
    assert.ok(fs.lstatSync(path.join(root,'server.js')).isFile(), '没有找到旧的 server.js');
    return root;
}
function ffmpeg(slot, archive, previous) {
    const zip = archive ? path.resolve(archive) : path.join(pkg,name+'.zip');
    if (archive || fs.existsSync(zip)) {
        assert.equal(fileHash(zip),releaseHash,'FFmpeg 压缩包 SHA-256 不符，已中止');
        const bin = directory(path.join(slot,'bin'));
        // The official archive has an exact, pinned digest. Only these files are extracted.
        child(process.platform === 'win32' ? 'tar.exe' : 'bsdtar',
            ['-xf',zip,'-C',bin,'--strip-components','1',name+'/bin/ffmpeg.exe',name+'/LICENSE',name+'/README.txt']);
        const binary = path.join(bin,'bin','ffmpeg.exe');
        assert.equal(fileHash(binary),'ed8f66cb877087a96f5bbb40a2944f0e764f2ad8870d5cb647360d912e62bc07','FFmpeg 校验失败');
        fs.renameSync(binary,path.join(bin,'ffmpeg.exe'));
        console.log('FFmpeg 9.1 Windows x64 · SHA-256 OK');
    } else if (previous && fs.existsSync(path.join(previous,'bin','ffmpeg.exe'))) {
        const from = path.join(previous,'bin');
        if (fileHash(path.join(from,'ffmpeg.exe')) === 'ed8f66cb877087a96f5bbb40a2944f0e764f2ad8870d5cb647360d912e62bc07')
            fs.cpSync(from,path.join(slot,'bin'),{recursive:true});
    }
}
function publish(root, expected, data) {
    const dest = path.join(root,'server.js');
    const tmp = path.join(root,'.caih-entry-' + randomBytes(10).toString('hex') + '.tmp');
    fs.writeFileSync(tmp, data, {flag:'wx', flush:true});
    assert.equal(fileHash(tmp),sha(data),'写入入口时校验失败');
    assert.equal(fileHash(dest),expected,'入口文件已变化，保留现场并停止切换');
    fs.renameSync(tmp,dest);
}
function install(root, options) {
    const old = fs.readFileSync(path.join(root,'server.js'));
    const priorId = matchSlot(old);
    const id = Date.now()+'-'+randomBytes(6).toString('hex');
    const releases = directory(path.join(root,'.caih-releases'));
    const backups = directory(path.join(root,'.caih-backups'));
    const previous = priorId && path.join(releases,priorId);
    const defaults = previous ? JSON.parse(fs.readFileSync(path.join(previous,'defaults.json'),'utf8')) : {};
    if (options['audio-kbps'] !== undefined) {
        assert.match(options['audio-kbps'], /^(0|[1-9]\d{0,7})$/, '上传预算应为非负整数，单位 kbit/s');
        defaults.AUDIO_KBPS = Number(options['audio-kbps']);
    }
    const backup = path.join(backups,id);
    fs.mkdirSync(backup);
    fs.writeFileSync(path.join(backup,'server.js'),old,{flag:'wx',flush:true});
    assert.equal(fileHash(path.join(backup,'server.js')),sha(old),'旧入口备份校验失败');
    console.log('旧入口已备份并核对 SHA-256',backup);
    const slot = path.join(releases,id);
    fs.mkdirSync(slot);
    for (const file of ['server.js','server','web','index.html','package.json','package-lock.json','node_modules',
        'tools/check-sources.js','tools/verify.js']) {
        const src = path.join(pkg,file);
        assert.ok(fs.existsSync(src),'升级包不完整，缺少 '+file);
        fs.cpSync(src,path.join(slot,file),{recursive:true,errorOnExist:true,force:false});
    }
    fs.writeFileSync(path.join(slot,'defaults.json'),JSON.stringify(defaults));
    ffmpeg(slot,options['ffmpeg-zip'],previous);
    const newEntry = fs.readFileSync(path.join(pkg,'deploy','entry.cjs'),'utf8').replaceAll('__SLOT__',id);
    const preflight = path.join(root,'.caih-check-'+id+'.cjs');
    fs.writeFileSync(preflight,newEntry,{flag:'wx'});
    try {
        child(process.execPath,[path.join(slot,'tools','verify.js')],{cwd:slot});
        // Validate the real local settings before switching, without starting a listener
        // or loading optional third-party scripts.
        child(process.execPath,['-e','require(process.argv[1]);',preflight],{cwd:root});
    } finally { fs.unlinkSync(preflight); }
    const record = {id, previous:sha(old), installed:sha(newEntry)};
    fs.writeFileSync(path.join(backup,'checksums.json'),JSON.stringify(record,null,2),{flag:'wx',flush:true});
    publish(root,record.previous,newEntry);
    console.log('已切换到版本',id,'。请启动原 Node 项目，再运行 node deploy.js verify 31415');
}
function rollback(root) {
    const old = fs.readFileSync(path.join(root,'server.js'));
    const id = matchSlot(old);
    if (!id) throw Error('当前入口未由此工具安装，没有可自动恢复的上一个版本');
    const backup = path.join(root,'.caih-backups',id);
    assert.ok(inside(fs.realpathSync(backup),root), '备份路径异常');
    const record = JSON.parse(fs.readFileSync(path.join(backup,'checksums.json'),'utf8'));
    const saved = fs.readFileSync(path.join(backup,'server.js'));
    assert.equal(record.id,id);
    assert.equal(sha(saved),record.previous,'旧入口校验失败，未更新');
    assert.equal(sha(old),record.installed,'当前入口有手工修改，未覆盖');
    publish(root,record.installed,saved);
    console.log('已恢复上一个入口，歌库未回退。请重新启动原 Node 项目。');
}
async function main() {
    const [major,minor] = process.versions.node.split('.').map(Number);
    if (major < 20 || (major === 20 && minor < 3)) throw Error('请使用 Node.js 20.3 或以上版本');
    if (mode === 'check' && !args.length) return require('./tools/verify').smoke();
    if (mode === 'verify' && args.length <= 1) {
        const port = Number(args[0] || 31415);
        assert.ok(Number.isInteger(port) && port > 0 && port <= 65535,'端口不正确');
        return require('./tools/verify').verify(port);
    }
    if (mode === 'rollback' && args.length === 1) return rollback(entryRoot(args[0]));
    if (mode === 'install') {
        const root = entryRoot(args.shift());
        const options = {};
        while (args.length) {
            const key = args.shift();
            if (!['--ffmpeg-zip','--audio-kbps'].includes(key) || !args[0]) throw Error('未知参数或缺少参数值 '+key);
            options[key.slice(2)] = args.shift();
        }
        return install(root,options);
    }
    throw Error('用法  node deploy.js check | install <绝对路径> [--audio-kbps 800] [--ffmpeg-zip <文件>] | verify [端口] | rollback <绝对路径>');
}
main().catch(err => { console.error('操作未完成',err.message); process.exitCode = 1; });
