// Generate a repeatable probe or compare line-level A/B recordings. Node.js, no dependencies.
import { readFileSync, writeFileSync } from 'node:fs';

const probes = [
  [50, -20], [80, -32], [80, -10], [1000, -18], [4000, -18],
  [6500, -36], [6500, -12], [10000, -18], [12500, -18],
];
const markerHz = 997;
const lead = 0.45;
const firstTone = 0.60; // relative to marker onset
const slot = 1.20;

function make(path) {
  const rate = 48000;
  const frames = Math.ceil((lead + firstTone + probes.length * slot) * rate);
  const out = Buffer.alloc(44 + frames * 4);
  out.write('RIFF', 0);
  out.writeUInt32LE(out.length - 8, 4);
  out.write('WAVEfmt ', 8);
  out.writeUInt32LE(16, 16);
  out.writeUInt16LE(1, 20);
  out.writeUInt16LE(2, 22);
  out.writeUInt32LE(rate, 24);
  out.writeUInt32LE(rate * 4, 28);
  out.writeUInt16LE(4, 32);
  out.writeUInt16LE(16, 34);
  out.write('data', 36);
  out.writeUInt32LE(frames * 4, 40);
  function tone(start, seconds, hz, level) {
    const offset = Math.round(start * rate);
    const count = Math.round(seconds * rate);
    const peak = 32767 * 10 ** (level / 20);
    for (let i = 0; i < count; i++) {
      const fade = Math.min(1, i / (0.01 * rate), (count - 1 - i) / (0.01 * rate));
      const sample = Math.round(peak * fade * Math.sin(2 * Math.PI * hz * i / rate));
      const at = 44 + 4 * (offset + i);
      out.writeInt16LE(sample, at);
      out.writeInt16LE(sample, at + 2);
    }
  }
  tone(lead, 0.25, markerHz, -18);
  probes.forEach(([hz, db], i) => tone(lead + firstTone + i * slot, 0.95, hz, db));
  writeFileSync(path, out, { flag: 'wx' });
}

function readPcm(path) {
  const bytes = readFileSync(path);
  if (bytes.toString('ascii', 0, 4) !== 'RIFF' || bytes.toString('ascii', 8, 12) !== 'WAVE')
    throw Error('Expected RIFF/WAVE: ' + path);
  let rate, stride, data;
  for (let i = 12; i + 8 <= bytes.length;) {
    const name = bytes.toString('ascii', i, i + 4);
    const length = bytes.readUInt32LE(i + 4);
    const start = i + 8;
    if (start + length > bytes.length) throw Error('Incomplete WAV: ' + path);
    if (name === 'fmt ') {
      if (length < 16 || bytes.readUInt16LE(start) !== 1 || bytes.readUInt16LE(start + 14) !== 16)
        throw Error('Export as 16-bit integer PCM WAV');
      rate = bytes.readUInt32LE(start + 4);
      stride = bytes.readUInt16LE(start + 12);
      if (![2, 4].includes(stride) || rate < 32000) throw Error('Use mono/stereo PCM, at least 32 kHz');
    }
    if (name === 'data') data = bytes.subarray(start, start + length);
    i = start + length + (length % 2);
  }
  if (!rate || !data) throw Error('Missing WAV format or samples');
  return { rate, length: Math.floor(data.length / stride), at: i => data.readInt16LE(i * stride) / 32768 };
}

function analyze(path) {
  const pcm = readPcm(path);
  const { rate } = pcm;
  // Locate the 997 Hz sync burst. Relative timing removes constant Bluetooth/recorder delay.
  const n = Math.round(0.04 * rate);
  const coef = 2 * Math.cos(2 * Math.PI * markerHz / rate);
  let onset = -1;
  for (let i = 0; i + n < pcm.length; i += Math.round(rate * 0.01)) {
    let prev = 0, prev2 = 0, power = 0;
    for (let j = i; j < i + n; j++) {
      const x = pcm.at(j);
      const next = x + coef * prev - prev2;
      prev2 = prev;
      prev = next;
      power += x * x;
    }
    const matched = 2 * (prev * prev + prev2 * prev2 - coef * prev * prev2) / n;
    if (power > n * 1e-8 && matched > 0.80 * power) { onset = i; break; }
  }
  if (onset < 0) throw Error('Missing sync burst: ' + path);
  return probes.map(([hz], i) => {
    const start = onset + Math.round((firstTone + i * slot + 0.45) * rate);
    const count = Math.round(0.36 * rate);
    if (start + count > pcm.length) throw Error('Incomplete tone sequence: ' + path);
    let power = 0, crossings = 0;
    let last = pcm.at(start);
    for (let j = start; j < start + count; j++) {
      const x = pcm.at(j);
      if (Math.abs(x) >= 32767 / 32768) throw Error('Clipped recording: ' + path);
      power += x * x;
      if (last <= 0 && x > 0) crossings++;
      last = x;
    }
    if (Math.abs(crossings * rate / count - hz) > Math.max(4, hz * 0.02) || power === 0)
      throw Error('Unexpected tone at ' + hz + ' Hz in ' + path);
    return 10 * Math.log10(power / count);
  });
}

const [action, first, second] = process.argv.slice(2);
if (action === 'make' && first && !second) {
  make(first);
} else if (action === 'compare' && first && second) {
  const dry = analyze(first);
  const wet = analyze(second);
  console.log('Frequency Hz | Input peak dBFS | Output change dB (left or mono)');
  probes.forEach(([hz, db], i) => console.log(hz, db, (wet[i] - dry[i]).toFixed(2)));
} else {
  throw Error('Use: node tools/listening-check.mjs make tones.wav  OR  compare dry.wav wet.wav');
}
