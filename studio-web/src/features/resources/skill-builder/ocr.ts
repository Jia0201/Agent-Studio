import {createWorker, OEM} from 'tesseract.js';

const assets = '/assets/skill-ocr-v1';

/** Worker, WASM and language data all come from the workbench origin. */
export async function recognize(image: HTMLCanvasElement) {
  let timer: ReturnType<typeof setTimeout> | undefined;
  let rejectJob: (reason: Error) => void;
  const failure = new Promise<never>((_, reject) => {
    rejectJob = reject;
    timer = setTimeout(() => reject(new Error('文字识别超时，请缩小图片后重试。')), 60000);
  });
  const ready = createWorker('chi_sim+eng', OEM.LSTM_ONLY, {
    langPath: assets, workerPath: assets + '/worker.min.js', corePath: assets + '/tesseract-core-lstm.wasm.js',
    workerBlobURL: false, cacheMethod: 'none',
    errorHandler: () => rejectJob(new Error('文字识别失败，请检查图片或本地识别资源。')),
  });
  try {
    const worker = await Promise.race([ready, failure]);
    const {data} = await Promise.race([worker.recognize(image), failure]);
    return data.text.trim();
  } finally {
    clearTimeout(timer);
    void ready.then(worker => worker.terminate()).catch(() => {});
  }
}
