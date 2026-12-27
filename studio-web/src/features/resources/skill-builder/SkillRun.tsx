import {CircleCheck, CircleHelp, FileCheck2, FilePenLine, Paperclip} from 'lucide-react';
import {BuilderExecution} from '@/shared/ui/BuilderExecution';
import {BuilderReply} from '@/shared/ui/BuilderReply';
import {StudioBrandMark} from '@/layout/AgentSidebar';
import {MarkdownMessage} from '@/shared/ui/MarkdownMessage';
import {SessionDownloads} from '@/shared/ui/SessionFiles';
import type {CreationTurn, SkillBuilder} from './useSkillBuilder';

type LiveTurn = NonNullable<SkillBuilder['live']>;

export function SkillTurn({turn, paused, onReveal}: {
  turn: CreationTurn | LiveTurn; paused: boolean; onReveal: () => void;
}) {
  const complete = 'requestKey' in turn;
  const failed = !complete && !!turn.failed;
  const file = !complete && !failed && !paused ? turn.preview?.files.at(-1) : undefined;
  return <div>
    <div className="ab-user sb-user">{turn.input}
      {turn.materials.map(name => <small key={name}><Paperclip/>{name}</small>)}
    </div>
    <div className="ab-assistant"><StudioBrandMark/>Skill 创建助手</div>
    <BuilderExecution records={turn.records} steps={turn.agentSteps} replying={!!turn.reply}
      finished={complete || failed} paused={paused}/>
    {failed && <p className="sb-problem">本轮未应用修改</p>}
    <BuilderReply text={turn.reply} streaming={!complete && !failed && !paused} onReveal={onReveal}>
      {complete && <MarkdownMessage text={turn.reply}/>}
    </BuilderReply>
    {file && <div className="sb-file-progress" role="status">
      <FilePenLine aria-hidden="true"/>{file.complete ? '已接收预览' : '正在起草'} <bdi>{file.path}</bdi>
    </div>}
    {complete && <SkillChanges turn={turn}/>}
  </div>;
}

function SkillChanges({turn}: {turn: CreationTurn}) {
  const pending = turn.state === 'pending';
  const FieldIcon = pending && turn.mode === 'step' ? CircleHelp : CircleCheck;
  return <>
    <SessionDownloads sessionId={turn.requestKey} runId={turn.runId} files={turn.generatedFiles} generated/>
    {turn.state === 'rejected' && <p>已拒绝待确认的修改</p>}
    {(turn.changedFields.length > 0 || turn.changedFiles.length > 0) &&
      <section className="ab-summary sb-summary" aria-label="本轮变更">
        <strong>{pending ? '请在文件预览中确认修改' : turn.state === 'approved' ? '已确认修改' : '本轮变更'}</strong>
        {turn.changedFields.map(field => <div key={field}><FieldIcon/>{field}</div>)}
        {!!turn.changedFiles.length && <ul className="sb-produced" aria-label="本轮文件变更">
          {turn.changedFiles.map(file => <li key={file.path}>
            {pending && file.needsReview ? <><CircleHelp/>待确认 · </> : <FileCheck2/>}{file.created ? '新增' : '修改'} <bdi>{file.path}</bdi>
          </li>)}
        </ul>}
      </section>}
  </>;
}
