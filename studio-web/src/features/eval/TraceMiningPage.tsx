import { useState } from 'react';
import { ArrowLeft } from 'lucide-react';
import { Button, Input } from '@/shared/ui';
import { errorText } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { useEditorGuard } from '@/features/studio/useNavigationGuard';
import type { EvalSuiteRecord } from '@/features/agents/eval/client';
import { TracePicker, createTraceSuite, type TraceChoice } from './TracePicker';
import type { Application } from './useEvaluationDirectory';

export function TraceMiningPage({app,onSaved,onClose}:{
  app:Application;onSaved:(suite:EvalSuiteRecord)=>void;onClose:()=>void;
}) {
  const initial = (app.name + ' · Trace 回归').slice(0,120);
  const [name,setName] = useState(initial);
  const [picked,setPicked] = useState<TraceChoice[]>([]);
  const [key,setKey] = useState(clientUuid);
  const [busy,setBusy] = useState(false);
  const [error,setError] = useState('');
  const {guard,requestLeave} = useEditorGuard(!!picked.length || name!==initial);
  const close = () => requestLeave(onClose);
  function change() {setError(''); setKey(clientUuid());}
  async function submit() {
    if (busy || !picked.length || !name.trim()) return;
    setBusy(true);
    try {onSaved(await createTraceSuite(app.id,name.trim(),picked,key));}
    catch(cause) {setError(errorText(cause));}
    finally {setBusy(false);}
  }
  return <main className="evalc-dialog evalc-workpage">
    <header><Button variant="ghost" onClick={close} disabled={busy}><ArrowLeft/>返回</Button>
      <h1>从 Trace 挖掘</h1><span className="evalc-note">{app.name}</span></header>
    <div className="evalc-dialog__scroll">
      <label>评测集名称<Input value={name} maxLength={120} disabled={busy}
        onChange={e=>{setName(e.target.value); change();}}/></label>
      <TracePicker applicationId={app.id} selected={picked} busy={busy}
        onChange={next=>{setPicked(next);change();}}/>
    </div>
    {error && <p role="alert">{error}</p>}
    <footer><Button disabled={busy} onClick={close}>取消</Button>
      <Button variant="default" disabled={busy || !picked.length || !name.trim()} onClick={()=>void submit()}>
        生成回归集 ({picked.length})</Button></footer>{guard}
  </main>;
}
