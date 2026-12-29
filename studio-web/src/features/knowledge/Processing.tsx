import { useEffect, useRef, useState } from 'react';
import { CircleAlert } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, Tooltip } from '@/shared/ui';
import { fileDraft, fileSettings, UploadProcessing } from './UploadProcessing';
import { ModelUsage } from './KnowledgeItems';
import {
  docPath, enhanced, processingIssue, useRequest,
  type Base, type Doc, type Processing,
} from './api';
export const statusLabels = {pending:'排队中', processing:'加工中', ready:'已完成'};
export function documentState(doc:Doc) {
  if (doc.indexStatus === 'paused' || doc.indexStatus === 'failed' || doc.indexStatus === 'outdated') return undefined;
  return doc.indexStatus === 'processing' || doc.indexStatus === 'pending' ? doc.indexStatus : 'ready';
}
export function IndexStatus({doc,compact=false}: {doc:Doc;compact?:boolean}) {
  if (doc.indexStatus === 'paused') return <span className="kb-index" data-status="paused"><i/>待继续</span>;
  const status = documentState(doc);
  const issue = !status || !!doc.indexError;
  const label = <span className="kb-index" data-status={issue ? 'failed' : status}>
    {issue ? <CircleAlert/> : <i/>}
    {status ? statusLabels[status] : doc.indexStatus === 'failed' ? '加工失败' : '请重建索引'}
    {status === 'processing' && doc.indexProgress != null && ' ' + doc.indexProgress + '%'}
  </span>;
  if (compact) return label;
  const badge = doc.indexError ? <Tooltip content={processingIssue(doc.indexError)}>{label}</Tooltip> : label;
  return doc.usage ? <span className="kb-task-status">{badge}<ModelUsage usage={doc.usage} compact/></span> : badge;
}

type SettingsProps = {base:Base; processing:Processing; refresh:()=>void};

export function ReindexDialog({base,processing,selected,documents,onClose,refresh}: SettingsProps & {
  selected:Doc[]; documents:Doc[]; onClose:()=>void;
}) {
  const [revision] = useState(processing.revision);
  const [accepted, setAccepted] = useState(0);
  const [busy, setBusy] = useState(false);
  const [resplit, setResplit] = useState(false);
  const single = selected.length === 1 ? selected[0] : undefined;
  const retry = single?.indexStatus === 'failed';
  const requiresVision = !!single?.mimeType?.startsWith('image/') && !(single.processing?.multimodal ?? processing.multimodal);
  const [adjust, setAdjust] = useState(requiresVision);
  const [planDraft, setPlanDraft] = useState(() => fileDraft(selected[0],processing,selected[0].processing));
  const changedPlan = single && adjust ? fileSettings(single,planDraft,processing) : undefined;
  const invalid = adjust && (!changedPlan?.plan || (requiresVision && !changedPlan.plan.multimodal));
  const request = useRequest<{accepted:boolean}>();
  const done = accepted === selected.length;
  const close = () => {if (!busy) onClose();};
  const changed = (doc:Doc) => processing.revision !== revision ||
    !documents.some(d => d.id === doc.id && d.revision === doc.revision && d.indexStatus === doc.indexStatus);
  const stale = !done && !busy && selected.slice(accepted).some(changed);
  // A batch can outlive a poll interval. Verify each remaining document against the latest snapshot.
  const latest = useRef<typeof changed | null>(changed);
  useEffect(() => {
    latest.current = changed;
    return () => {latest.current = null;};
  });
  async function rebuild() {
    if (busy || request.unknown || stale || invalid) return;
    setBusy(true);
    for (let i = accepted; i < selected.length; i++) {
      const doc = selected[i];
      if (!latest.current || latest.current(doc)) break;
      const options = adjust ? {resplit:true,processing:changedPlan?.plan,revision:doc.revision,profileRevision:revision}
        : resplit ? {resplit:true} : {};
      const result = await request.submit(docPath(base.id,doc.id) + '/reindex', options);
      if (!result?.accepted) break;
      setAccepted(i + 1);
    }
    if (latest.current) {
      setBusy(false);
      refresh();
    }
  }
  return <Dialog open onOpenChange={open => {if (!open) close();}}>
    <DialogContent className={adjust ? 'kb-modal kb-configure' : 'kb-modal'}>
      <DialogTitle>{done ? '加工任务已提交' : retry ? '重新加工文档？' : '重建索引？'}</DialogTitle>
      <DialogDescription>{done ? '请在文档列表查看加工进度和结果。' :
        (selected.length === 1 ? '「' + selected[0].name + '」' : '当前筛选范围内 ' + selected.length + ' 份待处理文档') +
        (adjust || resplit ? '将从原件重新切片。' : '将按各文件原设置重新加工并保留手动修改。') + (enhanced(processing) ? '内容会发送给所选模型。' : '')}</DialogDescription>
      {!done && single && <label className="kb-resplit">
        <input type="checkbox" checked={adjust} disabled={busy || request.unknown || requiresVision}
          onChange={e => {setAdjust(e.target.checked); setResplit(false);}}/>调整此文件的加工方式并重新切片</label>}
      {!done && single && adjust && <UploadProcessing file={single} p={processing} draft={planDraft}
        locked={busy || request.unknown || stale} change={setPlanDraft}/>}
      {!done && requiresVision && !planDraft.multimodal && <p role="alert">请开启图片增强后再重建。</p>}
      {!done && !adjust && <label className="kb-resplit"><input type="checkbox" disabled={busy || request.unknown || accepted > 0}
        checked={resplit} onChange={e => setResplit(e.target.checked)}/>从原件重新切片</label>}
      {(resplit || adjust) && !done && <p role="alert">重新切片将覆盖所选文档的全部手动修改，无法撤销。</p>}
      {(!!accepted || busy) && <p role="status">已提交 {accepted} / {selected.length} 份</p>}
      {stale && <p role="alert">设置或文档状态已变化，请返回列表重新选择。</p>}
      {request.error && <p role="alert">{request.error}</p>}
      <footer>
        <Button disabled={busy} onClick={close}>{done ? '完成' : '关闭'}</Button>
        {!done && <Button variant="default" disabled={request.unknown || stale || invalid} loading={busy} loadingLabel="提交中…" onClick={rebuild}>
          {accepted ? '继续提交' : (resplit || adjust) ? '确认覆盖并重切' : retry ? '重新加工' : '确认重建'}</Button>}
      </footer>
    </DialogContent>
  </Dialog>;
}
