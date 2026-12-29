import {useState} from 'react';
import type {AgentRunView, ChannelClient} from '@/lib/channel';

type Ticket = NonNullable<AgentRunView['scriptApproval']>;

export function ScriptApproval({client, run, ticket, fail}: {
  client: ChannelClient; run: AgentRunView; ticket: Ticket; fail: (error: unknown) => void;
}) {
  const [code, setCode] = useState('');
  const [state, setState] = useState<'ready'|'loading'|'sent'>('ready');
  const disabled = state !== 'ready' || !(Date.parse(ticket.expiresAt) > Date.now());
  async function submit(decision?: 'approve'|'reject') {
    if (disabled || (decision === 'approve' && !code)) return;
    setState('loading');
    try {
      const response = await client.approval(run.sessionId, run.id, ticket.approvalId, decision);
      if (response.runId !== run.id || response.approvalId !== ticket.approvalId) throw new Error();
      if (decision) {setCode(''); setState('sent'); return;}
      if (!response.code || response.inputSha256 !== ticket.inputSha256) throw new Error();
      const signed = ticket.language === 'python' ? response.code : 'studio_'+ticket.language+'\0'+response.code;
      const digest = await crypto.subtle.digest('SHA-256',new TextEncoder().encode(signed));
      if (Array.from(new Uint8Array(digest),n=>n.toString(16).padStart(2,'0')).join('') !== ticket.inputSha256)
        throw new Error();
      setCode(response.code);
      setState('ready');
    } catch (error) {setState('ready'); fail(error);}
  }
  return <section className="notice" aria-label="脚本确认">
    {state === 'sent' ? <span>已提交决定</span> : <div style={{minWidth:0}}>
      <strong>允许本次运行 {ticket.language} 脚本？</strong>
      <p>脚本在禁网沙箱运行，可以使用已授权的文件。</p>
      {code ? <pre style={{maxHeight:220,overflow:'auto'}}>{code}</pre> :
        <button type="button" disabled={disabled} onClick={()=>void submit()}>查看代码</button>}
      <button type="button" disabled={disabled} onClick={()=>void submit('reject')}>拒绝</button>
      <button type="button" disabled={disabled || !code} onClick={()=>void submit('approve')}>同意本次执行</button>
    </div>}
  </section>;
}
