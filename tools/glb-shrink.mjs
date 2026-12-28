// 3D 模型瘦身：把 assets/3D 里边长超过 1024 的 WebP 贴图降到 1024 并以 q88 重编码，几何数据（EXT_meshopt_compression 段）原字节搬运、偏移重算。
// 依赖：node 18+，本目录外单独装依赖即可，不进构建
//   npm i meshoptimizer sharp
// 用法：
//   node tools/glb-shrink.mjs android/app/src/main/assets/3D %TEMP%\glb-out
// 说明：脚本会把结果写到输出目录并逐段解码校验；只有体积确实变小、且 meshopt 段能完整解出来的图才会被写出。
//       assets/3D 不入库，压缩完把输出目录里体积变小的文件覆盖回 assets/3D 即可。
// 3D 资源瘦身：重编码 GLB 里的 WebP 贴图（超大贴图降到 1024，统一 q80），几何数据原样搬运。
// 只改 buffer 0（BIN 块）里 image 视图的载荷与 meshopt 压缩段的偏移，不动顶点/索引内容。
const fs = require('fs');
const path = require('path');
const sharp = require('sharp');
const { MeshoptDecoder } = require('meshoptimizer');

const MAX_TEX = 1024;   // 只动边长超过 1024 的大贴图；小贴图逐字节保持原样，避免无谓的画质损失
const QUALITY = 88;

function parseGlb(buf) {
  const total = buf.readUInt32LE(8);
  let off = 12, json = null, bin = null;
  while (off < total) {
    const len = buf.readUInt32LE(off), type = buf.readUInt32LE(off + 4);
    const data = buf.subarray(off + 8, off + 8 + len);
    if (type === 0x4e4f534a) json = JSON.parse(data.toString('utf8').replace(/\0+$/, ''));
    else if (type === 0x004e4942) bin = Buffer.from(data);
    off += 8 + len + ((4 - (len % 4)) % 4);
  }
  return { json, bin };
}

function buildGlb(json, bin) {
  let j = Buffer.from(JSON.stringify(json), 'utf8');
  const jPad = (4 - (j.length % 4)) % 4;
  if (jPad) j = Buffer.concat([j, Buffer.alloc(jPad, 0x20)]);
  const bPad = (4 - (bin.length % 4)) % 4;
  const b = bPad ? Buffer.concat([bin, Buffer.alloc(bPad)]) : bin;
  const head = Buffer.alloc(12);
  head.writeUInt32LE(0x46546c67, 0);
  head.writeUInt32LE(2, 4);
  head.writeUInt32LE(12 + 8 + j.length + 8 + b.length, 8);
  const jh = Buffer.alloc(8);
  jh.writeUInt32LE(j.length, 0); jh.writeUInt32LE(0x4e4f534a, 4);
  const bh = Buffer.alloc(8);
  bh.writeUInt32LE(b.length, 0); bh.writeUInt32LE(0x004e4942, 4);
  return Buffer.concat([head, jh, j, bh, b]);
}

async function shrinkImage(bytes, mime) {
  const im = sharp(bytes, { failOn: 'none' });
  const meta = await im.metadata();
  const big = Math.max(meta.width || 0, meta.height || 0) > MAX_TEX;
  let pipe = sharp(bytes, { failOn: 'none' });
  if (big) pipe = pipe.resize({ width: MAX_TEX, height: MAX_TEX, fit: 'inside', withoutEnlargement: true });
  const out = await pipe.webp({ quality: QUALITY, alphaQuality: 90, effort: 6 }).toBuffer();
  return { buf: out, big, w: meta.width, h: meta.height };
}

async function main() {
  const src = process.argv[2], dst = process.argv[3];
  await MeshoptDecoder.ready;
  fs.mkdirSync(dst, { recursive: true });
  let totalBefore = 0, totalAfter = 0;
  for (const f of fs.readdirSync(src).filter(x => x.toLowerCase().endsWith('.glb'))) {
    const raw = fs.readFileSync(path.join(src, f));
    const { json, bin } = parseGlb(raw);
    const views = json.bufferViews || [];
    const imgViews = new Map();
    (json.images || []).forEach((im, idx) => imgViews.set(im.bufferView, idx));

    // 1) 先算出每张贴图的新字节
    const newImg = new Map();
    let saved = 0;
    for (const [vi, imIdx] of imgViews) {
      const v = views[vi];
      if (!v || (v.buffer || 0) !== 0) continue;
      const old = bin.subarray(v.byteOffset || 0, (v.byteOffset || 0) + v.byteLength);
      if (!(old.toString('ascii', 0, 4) === 'RIFF' && old.toString('ascii', 8, 12) === 'WEBP')) continue;
      const meta = await sharp(old, { failOn: 'none' }).metadata();
      if (Math.max(meta.width || 0, meta.height || 0) <= MAX_TEX) continue;   // 本来就不大，别动它
      const r = await shrinkImage(old, json.images[imIdx].mimeType);
      if (r.buf.length < old.length) {
        newImg.set(vi, r.buf);
        saved += old.length - r.buf.length;
        console.log(`   img#${imIdx} ${r.w}x${r.h}${r.big ? '→' + MAX_TEX : ''} ${(old.length / 1024).toFixed(0)}KB→${(r.buf.length / 1024).toFixed(0)}KB`);
      }
    }
    if (newImg.size === 0) { console.log(`${f}: 无需处理`); continue; }

    // 2) 重排 buffer 0：按视图顺序搬运载荷，贴图换新字节，meshopt 段跟着改扩展偏移
    const segs = [];
    for (let vi = 0; vi < views.length; vi++) {
      const v = views[vi];
      const ext = v.extensions && v.extensions.EXT_meshopt_compression;
      if (ext && (ext.buffer || 0) === 0) segs.push({ vi, kind: 'ext', ext, len: ext.byteLength, at: ext.byteOffset || 0 });
      else if ((v.buffer || 0) === 0) segs.push({ vi, kind: 'view', len: v.byteLength, at: v.byteOffset || 0 });
    }
    segs.sort((a, b) => a.at - b.at);
    const parts = [];
    let cursor = 0;
    for (const s of segs) {
      let payload;
      if (s.kind === 'view' && newImg.has(s.vi)) payload = newImg.get(s.vi);
      else payload = bin.subarray(s.at, s.at + s.len);
      const pad = (4 - (cursor % 4)) % 4;
      if (pad) { parts.push(Buffer.alloc(pad)); cursor += pad; }
      if (s.kind === 'ext') s.ext.byteOffset = cursor; else views[s.vi].byteOffset = cursor;
      parts.push(payload); cursor += payload.length;
      s.newAt = cursor;
    }
    const nbin = Buffer.concat(parts);
    json.buffers[0].byteLength = nbin.length;
    // 3) 校一遍：每个 meshopt 段解出来要跟声明的 count/stride 对得上
    for (const s of segs) {
      if (s.kind !== 'ext') continue;
      const ext = s.ext;
      const comp = nbin.subarray(ext.byteOffset, ext.byteOffset + ext.byteLength);
      try {
        const out = await MeshoptDecoder.decodeGltfBufferAsync(ext.count, ext.byteStride, new Uint8Array(comp), ext.mode, ext.filter);
        if (out.byteLength !== ext.count * ext.byteStride) throw new Error('长度不符');
      } catch (e) {
        throw new Error(`${f} 视图#${s.vi} 压缩段校验失败：${e.message}`);
      }
    }
    const outGlb = buildGlb(json, nbin);
    fs.writeFileSync(path.join(dst, f), outGlb);
    totalBefore += raw.length; totalAfter += outGlb.length;
    console.log(`${f}: ${(raw.length / 1048576).toFixed(2)}MB → ${(outGlb.length / 1048576).toFixed(2)}MB  贴图省 ${(saved / 1024).toFixed(0)}KB`);
    // 回读校验
    const re = parseGlb(fs.readFileSync(path.join(dst, f)));
    if (!re.json || !re.bin) throw new Error(`${f} 回读失败`);
  }
  console.log(`合计 ${(totalBefore / 1048576).toFixed(2)}MB → ${(totalAfter / 1048576).toFixed(2)}MB，省 ${((totalBefore - totalAfter) / 1048576).toFixed(2)}MB`);
}
main().catch(e => { console.error('FAIL', e.message); process.exit(1); });
