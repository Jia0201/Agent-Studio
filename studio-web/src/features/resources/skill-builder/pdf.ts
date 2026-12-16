import {getDocument, GlobalWorkerOptions} from 'pdfjs-dist';
import pdfWorker from 'pdfjs-dist/build/pdf.worker.min.mjs?url';

GlobalWorkerOptions.workerSrc = pdfWorker;

export async function pdfText(file: File) {
  const task = getDocument({
    data: new Uint8Array(await file.arrayBuffer()), isEvalSupported: false, useWasm: false,
    useWorkerFetch: false, maxImageSize: 12_000_000, stopAtErrors: true, verbosity: 0,
  });
  const timer = setTimeout(() => void task.destroy(), 120000);
  try {
    const doc = await task.promise;
    if (doc.numPages > 60) throw new Error('PDF 最多 60 页，请先拆分文档。');
    let output = '', scanned = 0;
    for (let n = 1; n <= doc.numPages; n++) {
      const page = await doc.getPage(n);
      const {items} = await page.getTextContent();
      let text = items.map(item => 'str' in item ? item.str + (item.hasEOL ? '\n' : ' ') : '').join('').trim();
      if (!text) {
        if (++scanned > 6) throw new Error('扫描版 PDF 最多识别 6 页，请先拆分文档。');
        const size = page.getViewport({scale: 1});
        const viewport = page.getViewport({scale: Math.min(2, 2048 / Math.max(size.width, size.height))});
        const canvas = document.createElement('canvas');
        canvas.width = Math.ceil(viewport.width);
        canvas.height = Math.ceil(viewport.height);
        await page.render({canvas, viewport}).promise;
        text = await (await import('./ocr')).recognize(canvas);
      }
      page.cleanup();
      output += text + '\n';
      if (output.length > 16001) throw new Error('PDF 文字超过 16,000 字，请先拆分文档。');
    }
    return output;
  } finally {
    clearTimeout(timer);
    await task.destroy();
  }
}
