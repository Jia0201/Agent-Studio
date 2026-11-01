import { readFileSync } from 'node:fs';

// 本机 sharp 生成的 2×2 灰色 PNG，完整像素解码已验证；WAV 为 8 kHz、单声道、16 bit PCM。
export const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAACXBIWXMAAAPoAAAD6AG1e1JrAAAADklEQVQImWMIAAMGCAUAGk4DwdSoly0AAAAASUVORK5CYII=', 'base64');
export function makeWav(seconds = 1) {
  const rate = 8000, length = Math.floor(rate * seconds), out = Buffer.alloc(44 + length * 2);
  out.write('RIFF'); out.writeUInt32LE(out.length - 8, 4); out.write('WAVEfmt ', 8);
  out.writeUInt32LE(16, 16); out.writeUInt16LE(1, 20); out.writeUInt16LE(1, 22);
  out.writeUInt32LE(rate, 24); out.writeUInt32LE(rate * 2, 28); out.writeUInt16LE(2, 32); out.writeUInt16LE(16, 34);
  out.write('data', 36); out.writeUInt32LE(length * 2, 40);
  for (let i = 0; i < length; i++) out.writeInt16LE(Math.round(Math.sin(i * 2 * Math.PI * 440 / rate) * 2000), 44 + i * 2);
  return out;
}
export const wav = makeWav();
export const mp4 = readFileSync(new URL('./video.mp4', import.meta.url));
