// Mechanical renderer for the authored DOT architecture sources.
// Usage: NODE_PATH=<bundled node_modules> node render-diagrams.cjs
const fs = require('node:fs');
const path = require('node:path');
const { instance } = require('@viz-js/viz');
const root = __dirname;
const esc = s => s.replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('"','&quot;');
async function main() {
  const viz = await instance();
  const files = fs.readdirSync(path.join(root,'diagrams')).filter(f=>f.endsWith('.dot')).sort();
  const pages = [];
  for (const file of files) {
    const dot = fs.readFileSync(path.join(root,'diagrams',file),'utf8');
    const result = viz.render(dot, {format:'svg'});
    if (result.status !== 'success') throw new Error(JSON.stringify(result.errors));
    const svg = result.output.replace(/<\?xml[^>]*>/g,'').replace(/<!DOCTYPE[\s\S]*?\]?>/g,'');
    fs.writeFileSync(path.join(root,'diagrams',file.replace('.dot','.svg')), svg);
    const label = dot.match(/label="(A\d\d[^"\n]*)"/)[1];
    pages.push({file,label,svg});
    console.log(file, result.status);
  }
  const style = `*{box-sizing:border-box}body{margin:0;background:#ececeb;color:#202020;font-family:Arial,"PingFang SC",sans-serif}.page{width:1600px;height:1000px;background:white;position:relative;margin:24px auto;padding:34px 44px 62px;page-break-after:always}.eyebrow{font-size:15px;color:#737373;letter-spacing:2px;margin-bottom:14px}.diagram{height:830px;display:flex;align-items:center;justify-content:center}.diagram svg{max-width:100%;max-height:100%;height:auto;width:auto}footer{position:absolute;left:44px;right:44px;bottom:24px;display:flex;justify-content:space-between;border-top:1px solid #ddd;padding-top:14px;font-size:14px;color:#777}@media print{body{background:white}.page{margin:0}@page{size:1600px 1000px;margin:0}}`;
  const html = `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><title>Agent Studio · Architecture v0.3</title><style>${style}</style></head><body>${pages.map((p,i)=>`<section class="page" id="${p.file.slice(0,3)}" data-document-role="page" data-label="${esc(p.label)}" data-speaker-notes="设计提案；详细职责、边界、验证项见同目录ARCHITECTURE.md。"><div class="eyebrow">AGENT STUDIO / SOFTWARE ARCHITECTURE / V0.3</div><div class="diagram">${p.svg}</div><footer><span>${esc(p.label)}</span><span>设计提案 · 非已实现说明　${i+1} / ${pages.length}</span></footer></section>`).join('')}</body></html>`;
  fs.writeFileSync(path.join(root,'architecture-gallery.html'),html);
}
main().catch(e=>{console.error(e);process.exit(1)});
