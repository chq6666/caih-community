'use strict';
// Regenerate the launcher artwork with: npm install --prefix build/icon-tool @resvg/resvg-js@2.6.2
// Then run node tools/make-icons.js from the project root. The APK has no JS build dependency.
const fs = require('node:fs');
const path = require('node:path');
const { Resvg } = require('../build/icon-tool/node_modules/@resvg/resvg-js');
const res = path.resolve('app/src/main/res');
const bg = `<defs>
<linearGradient id="sky" x1="0" y1="0" x2="0.35" y2="1">
  <stop stop-color="#FFFAE3"/><stop offset="0.65" stop-color="#FFE2A3"/>
</linearGradient></defs><rect width="108" height="108" fill="url(#sky)"/>`;
const fg = `<defs>
<linearGradient id="groove" x1="0" x2="0.94" y1="0" y2="0.7">
 <stop stop-color="#16372F"/><stop offset="0.26" stop-color="#0A332D"/>
 <stop offset="0.45" stop-color="#256050"/><stop offset="0.52" stop-color="#134940"/>
 <stop offset="0.75" stop-color="#082E2A"/><stop offset="1" stop-color="#194B3C"/>
</linearGradient>
<linearGradient id="sun" x1="0.1" y1="0" x2="0.2" y2="0.95">
 <stop stop-color="#FF742E"/><stop offset="0.7" stop-color="#FFB24C"/><stop offset="1" stop-color="#FFE689"/>
</linearGradient>
</defs>
<circle cx="54" cy="54" r="28.3" fill="url(#groove)"/>
<g fill="none" stroke="#86BA8D" stroke-width=".34" opacity=".54">${[15,16.5,18,21.5,23,24.5,26].map(r =>
    '<circle cx="54" cy="54" r="'+r+'"/>').join('')}</g>
<circle cx="54" cy="54" r="12.8" fill="url(#sun)"/>
<circle cx="54" cy="54" r="2.4" fill="#FFEFC5"/>
<path d="M0 58 Q18 51 35 58 T75 57 T108 54 V108 H0Z" fill="#95C795"/>
<path d="M0 60 Q20 54 39 59 T77 59 T108 57 V108 H0Z" fill="#0A775D"/>
<path d="M0 69 Q19 57 45 65 T88 63 T108 63 V108 H0Z" fill="#075244"/>
<path d="M0 76 Q24 61 48 71 T89 68 T108 68 V108 H0Z" fill="#71B08A"/>
<path d="M0 79 Q24 65 49 74 T90 71 T108 73 V108 H0Z" fill="#073F35"/>
<path d="M39 60H70Q62 61.7 57 61.5Q49 63 64 64Q57 65.4 46 66Q52 65.2 55 64.6Q38 63.7 53 62.4L56 61.7Z" fill="#FFD986"/>
<path d="M48 67.9 Q58 67.5 65 66L54 69.7Z" fill="#F5AE56"/>`;
const svg = (drawing, box='0 0 108 108', radius=0) =>
    '<svg xmlns="http://www.w3.org/2000/svg" width="108" height="108" viewBox="' + box + '">' +
    (radius ? '<clipPath id="shape"><rect x="14" y="14" width="80" height="80" rx="' + radius +
        '"/></clipPath><g clip-path="url(#shape)">' + drawing + '</g>' : drawing) + '</svg>';
function save(filename, asset, size) {
    const bitmap = new Resvg(asset, { fitTo: { mode: 'width', value: size } }).render();
    fs.writeFileSync(filename, bitmap.asPng());
}
const square = svg(bg + fg, '14 14 80 80', 18);
const round = svg(bg + fg, '14 14 80 80', 40);
fs.mkdirSync('artwork', { recursive:true });
fs.writeFileSync('web/mark.svg', square);
save('artwork/launcher.png', square, 512);
save(path.join(res, 'drawable-xxxhdpi/ic_launcher_bg.png'), svg(bg), 432);
save(path.join(res, 'drawable-xxxhdpi/ic_launcher_fg.png'), svg(fg), 432);
for (const [name, size] of Object.entries({ mdpi:48, hdpi:72, xhdpi:96, xxhdpi:144, xxxhdpi:192 })) {
    const dir = path.join(res, 'mipmap-' + name);
    save(path.join(dir, 'ic_launcher.png'), square, size);
    save(path.join(dir, 'ic_launcher_round.png'), round, size);
}
