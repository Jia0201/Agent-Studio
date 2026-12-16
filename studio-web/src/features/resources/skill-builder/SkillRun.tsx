import {ChevronRight, CircleCheck, FileCheck2, LoaderCircle, Paperclip} from 'lucide-react';
import type {SkillBuilderRecord} from '@agent-studio/contracts/skill-workspace';
import {StudioBrandMark} from '@/layout/AgentSidebar';
import {MarkdownMessage} from '@/shared/ui/MarkdownMessage';
import {SessionDownloads} from '@/shared/ui/SessionFiles';
import type {CreationTurn, SkillBuilder} from './useSkillBuilder';

type LiveTurn = NonNullable<SkillBuilder['live']>;
const complete = {
  accepted:'已受理需求', context:'已整理上下文', runtime:'已建立创建助手会话', submitted:'已提交运行请求',
  model:'已调用模型', read_text:'已调用文本读取工具', write_text:'已调用文本写入工具',
  reply:'已收到完整回复', sandbox_closed:'已确认会话关闭', exported:'已写入并核对会话附件', validated:'已校验返回结果',
};
const pending = {
  accepted:'正在整理需求', context:'正在准备创建助手', runtime:'正在提交运行请求',
  submitted:'正在等待模型回复', model:'正在等待模型回复', read_text:'正在处理文件', write_text:'正在生成文件',
  reply:'正在核对运行结果', sandbox_closed:'正在核对返回内容', exported:'正在校验返回结果', validated:'正在同步结果',
};
const clock = new Intl.DateTimeFormat('zh-CN', {hour:'2-digit',minute:'2-digit',second:'2-digit',hour12:false});

export function liveStatus(live: LiveTurn) {
  const step = live.records.at(-1)?.step;
  if (!step) return '正在提交需求…';
  if (step === 'submitted' || step === 'model' || step === 'read_text' || step === 'write_text') {
    if (live.preview?.files.length) return '正在接收文件内容';
    if (live.reply) return '正在生成回复';
  }
  return pending[step];
}

function detail(record: SkillBuilderRecord) {
  if (record.step === 'context') {
    return [
      record.materials !== undefined && '物料 ' + record.materials + ' 份',
      record.files !== undefined && '文件 ' + record.files + ' 个',
    ].filter(Boolean).join(' · ');
  }
  if (record.step === 'runtime' && record.runner === 'harness') {
    if (record.environment === 'sandbox') return 'AgentScope Harness · 整会话隔离';
    if (record.environment === 'execution') return 'AgentScope Harness · 仅执行时隔离';
  }
}

function Records({records, turn, status, paused}: {
  records: SkillBuilderRecord[]; turn?:CreationTurn; status?:string; paused?:boolean;
}) {
  if (!records.length) return status
    ? <p className="sb-wait" role="status"><LoaderCircle className="sb-spin"/>{status}</p> : null;
  return <details className="ab-records" open={!turn}>
    <summary><ChevronRight aria-hidden="true"/>执行记录 · {records.length}
      {status && <span role="status"><LoaderCircle aria-hidden="true"/>{status}</span>}
      {paused && <span>等待核对结果</span>}
    </summary>
    <ol>{records.map(record => {
      const extra = detail(record);
      return <li key={record.step}>
        <CircleCheck aria-hidden="true"/>
        <span>{complete[record.step]}{extra && <small>{extra}</small>}</span>
        <time dateTime={record.at}>{clock.format(new Date(record.at))}</time>
      </li>;
    })}</ol>
    {turn && (turn.environment === 'agentscope' || turn.tools?.length || turn.scripts?.length) ?
      <footer>
        {turn.environment === 'agentscope' && <div>AgentScope · 原生服务</div>}
        {!!turn.tools?.length && <div>已调用工具 · {turn.tools.join('、')}</div>}
        {!!turn.scripts?.length && <div>已执行脚本 · {turn.scripts.join('、')}</div>}
      </footer> : null}
  </details>;
}

function Request({turn}: {turn: Pick<CreationTurn,'input'|'materials'>}) {
  return <>
    <div className="ab-user sb-user">{turn.input}
      {turn.materials.map(name => <small key={name}><Paperclip/>{name}</small>)}
    </div>
    <div className="ab-assistant"><StudioBrandMark/>创建助手</div>
  </>;
}

export function SkillTurn({turn}: {turn: CreationTurn}) {
  return <div>
    <Request turn={turn}/>
    <Records records={turn.records ?? []} turn={turn}/>
    <MarkdownMessage text={turn.reply}/>
    <SessionDownloads sessionId={turn.requestKey} runId={turn.runId} files={turn.generatedFiles} generated/>
    {(turn.changedFields.length > 0 || turn.changedFiles.length > 0) &&
      <section className="ab-summary sb-summary" aria-label="本轮变更">
        <strong>本轮变更</strong>
        {turn.changedFields.map(field => <div key={field}><CircleCheck/>{field}</div>)}
        {!!turn.changedFiles.length && <ul className="sb-produced" aria-label="本轮文件变更">
          {turn.changedFiles.map(file => <li key={file.path}>
            <FileCheck2/>{file.created ? '新增' : '修改'} <bdi>{file.path}</bdi>
          </li>)}
        </ul>}
      </section>}
  </div>;
}

export function LiveSkillTurn({b}: {b: SkillBuilder}) {
  const live = b.live;
  if (!live) return null;
  const running = b.busy === 'generate' && !b.pending;
  return <div>
    <Request turn={live}/>
    {running && !live.reply && !live.preview && live.records.length > 0 &&
      <p role="status">{b.doc ? '收到，我会结合当前文件核对修改要求。' : '收到，我会先核对需求和物料。'}</p>}
    <Records records={live.records} status={running ? liveStatus(live) : undefined} paused={!!b.pending}/>
    {live.failed && <p className="sb-problem">本轮未应用修改</p>}
    {live.reply && <p className={'sb-stream' + (running ? ' ab-reply-stream' : '')}
      data-streaming={running} aria-busy={running}>{live.reply}</p>}
  </div>;
}
