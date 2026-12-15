'use strict';
const path = require('node:path');
const fs = require('node:fs');
const { spawnSync } = require('node:child_process');
const binary = process.platform === 'win32' ? 'ffmpeg.exe' : 'ffmpeg';
function encoderPath(root) {
    const local = [path.join(__dirname, '..', 'bin', binary)];
    if (root) local.push(path.join(root, 'bin', binary), path.join(root, binary));
    return process.env.FFMPEG_PATH || local.find(file => fs.existsSync(file)) || binary;
}
function checkEncoder(root) {
    const executable = encoderPath(root);
    const res = spawnSync(executable, ['-hide_banner', '-encoders'], {
        encoding: 'utf8', timeout: 5000, windowsHide: true, maxBuffer: 512 * 1024
    });
    const available = res.status === 0;
    return { available, aac: available && /\s+aac\s+/.test(res.stdout), jpeg: available && /\s+mjpeg\s+/.test(res.stdout) };
}
module.exports = { encoderPath, checkEncoder };
