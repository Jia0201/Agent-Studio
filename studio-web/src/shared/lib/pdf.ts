import { getDocument, GlobalWorkerOptions } from 'pdfjs-dist/legacy/build/pdf.mjs';
import worker from 'pdfjs-dist/legacy/build/pdf.worker.min.mjs?url';

// Both sides must use the same compatibility build for clients without Uint8Array.toHex.
GlobalWorkerOptions.workerSrc = worker;

export function openPdf(bytes: ArrayBuffer, limits: { maxImageSize: number; stopAtErrors?: boolean }) {
  return getDocument({
    ...limits,
    data: new Uint8Array(bytes),
    useWasm: false,
    useWorkerFetch: false,
    verbosity: 0,
  });
}
