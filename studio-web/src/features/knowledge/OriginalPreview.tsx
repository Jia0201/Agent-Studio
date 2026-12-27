import { useEffect, useRef, useState } from 'react';
import { ChevronLeft, ChevronRight, Download, FileText, X } from 'lucide-react';
import type { PDFDocumentProxy } from 'pdfjs-dist';
import { apiResponse } from '@/shared/api/client';
import { Button, Dialog, DialogContent, DialogTitle } from '@/shared/ui';
import { docPath } from './api';
import { OriginalImage, type Target } from './Reader';

export type OriginalTarget = Target & {page?:number};

// Fetch the authenticated original. Never execute uploaded markup or hand a signed URL to a viewer.
function OriginalPages({path, pdf, start}:{path:string; pdf:boolean; start:number}) {
  const [document,setDocument] = useState<PDFDocumentProxy>();
  const [text,setText] = useState<string>();
  const [number,go] = useState(1);
  const [error,fail] = useState(false);
  const canvas = useRef<HTMLCanvasElement>(null);
  useEffect(() => {
    const controller = new AbortController();
    const {signal} = controller;
    let destroy:(() => void) | undefined;
    async function load() {
      const response = await apiResponse(path,{signal,cache:'no-store',redirect:'error'});
      const bytes = await response.arrayBuffer();
      if (signal.aborted) return;
      if (!pdf) {
        const data = new Uint8Array(bytes);
        const encoding = data[0] === 255 && data[1] === 254 ? 'utf-16le' :
          data[0] === 254 && data[1] === 255 ? 'utf-16be' : 'utf-8';
        try {setText(new TextDecoder(encoding,{fatal:true}).decode(data));}
        catch {setText(new TextDecoder('gb18030').decode(data));}
        return;
      }
      const [lib,worker] = await Promise.all([import('pdfjs-dist'),import('pdfjs-dist/build/pdf.worker.min.mjs?url')]);
      if (signal.aborted) return;
      lib.GlobalWorkerOptions.workerSrc = worker.default;
      const task = lib.getDocument({data:new Uint8Array(bytes),isEvalSupported:false,useWasm:false,
        useWorkerFetch:false,maxImageSize:24_000_000,verbosity:0});
      destroy = () => void task.destroy();
      const file = await task.promise;
      if (signal.aborted) return;
      go(Math.min(file.numPages, Math.max(1,start)));
      setDocument(file);
    }
    void load().catch(() => {if (!signal.aborted) fail(true);});
    return () => {controller.abort(); destroy?.();};
  },[path,pdf,start]);
  useEffect(() => {
    const surface = canvas.current;
    if (!document || !surface) return;
    let cancelled = false;
    let cancel:(() => void) | undefined;
    surface.hidden = true;
    async function draw(file:PDFDocumentProxy,element:HTMLCanvasElement) {
      const page = await file.getPage(number);
      if (cancelled) return;
      const size = page.getViewport({scale:1});
      const viewport = page.getViewport({scale:Math.min(1850 / size.width,3200 / size.height)});
      element.width = Math.ceil(viewport.width);
      element.height = Math.ceil(viewport.height);
      const rendering = page.render({canvas:element,viewport});
      cancel = () => rendering.cancel();
      await rendering.promise;
      if (!cancelled) {element.hidden = false;page.cleanup();}
    }
    void draw(document,surface).catch(() => {if (!cancelled) fail(true);});
    return () => {cancelled = true; cancel?.();};
  },[document,number]);
  if (error) return <p role="alert">无法预览，请下载原件查看。</p>;
  if (text != null) return <div className="kb-original-pane"><pre>{text}</pre></div>;
  if (!document) return <p role="status">正在读取原件…</p>;
  return <>
    <div className="kb-original-pane" key={number}><canvas ref={canvas} aria-label={'原件第 ' + number + ' 页'}/></div>
    {document.numPages > 1 && <div className="kb-original-pages">
      <Button variant="ghost" size="icon" aria-label="上一页" disabled={number <= 1} onClick={() => go(number-1)}><ChevronLeft/></Button>
      <span>{number} / {document.numPages}</span>
      <Button variant="ghost" size="icon" aria-label="下一页" disabled={number >= document.numPages} onClick={() => go(number+1)}><ChevronRight/></Button>
    </div>}
  </>;
}

export function OriginalPreview({target,onClose}:{target:OriginalTarget;onClose:()=>void}) {
  const path = docPath(target.baseId,target.documentId) + '/original';
  const ext = target.name.split('.').pop()?.toLowerCase() || '';
  const image = ['jpg','jpeg','png'].includes(ext);
  return <Dialog open onOpenChange={open => {if (!open) onClose();}}>
    <DialogContent className="kb-modal kb-original-preview" aria-describedby={undefined}>
      <header>
        <FileText/>
        <DialogTitle title={target.name}>{target.name}</DialogTitle>
        <Button asChild><a href={'/api' + path} download={target.name}><Download/>下载原件</a></Button>
        <Button size="icon" variant="ghost" onClick={onClose} aria-label="关闭原文"><X/></Button>
      </header>
      {image ? <OriginalImage target={target} mimeType={ext === 'png' ? 'image/png' : 'image/jpeg'}/> :
        ['pdf','txt','md','markdown','csv'].includes(ext)
          ? <OriginalPages path={path} pdf={ext === 'pdf'} start={target.page ?? 1}/>
          : <p className="kb-hint">请下载原件，使用本地应用打开。</p>}
    </DialogContent>
  </Dialog>;
}
