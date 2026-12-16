import {useEffect, useLayoutEffect, useRef, useState} from 'react';
import {useQuery, useQueryClient} from '@tanstack/react-query';
import {
  ArrowLeft, ArrowRight, BookOpenCheck, Braces, Check, ChevronLeft, ChevronRight, FileCode2, FileText,
  FlaskConical, GitCompareArrows, ListChecks, LoaderCircle, MessageSquareText, Plus, Search, Sparkles, Upload, Workflow,
} from 'lucide-react';
import {Button, Dialog, DialogContent, DialogDescription, DialogTitle, Input} from '@/shared/ui';
import {LiveSkillTurn, SkillTurn} from './SkillRun';
import {errorText} from '@/shared/api/client';
import {studioHref} from '@/router';
import {useNavigationGuard} from '@/features/studio/useNavigationGuard';
import {CreationBear} from '@/features/studio/builder/CreationBear';
import {CreationOrbit} from '@/features/studio/builder/CreationOrbit';
import {skillsQuery} from '../api/directoryQueries';
import {SkillPreview} from './SkillPreview';
import {LiveSkillPreview} from './LiveSkillPreview';
import {SkillComposer} from './SkillComposer';
import {SkillChecks} from './SkillChecks';
import {useSkillBuilder, type SkillBuilder} from './useSkillBuilder';
import '../styles/resources.css';
import '@/features/studio/builder/builder.css';
import './skill-builder.css';

const examples = [
  [ListChecks,'审核报销单','创建一个报销审核 Skill，按费用类型、金额上限和票据完整性逐项核对，输出问题清单和处理建议。'],
  [BookOpenCheck,'提炼操作流程','把我提供的操作手册整理成分步骤的 Skill，说明每一步需要的输入、判断条件和异常处理。'],
  [Braces,'用脚本校验数据','创建一个 Python 脚本型 Skill，检查 JSON 中的订单号和金额，拒绝空订单号和负金额，输出校验结果与原因。'],
] as const;
const improvements = [
  [Workflow,'优化流程','梳理当前执行流程，合并重复步骤，补充必要的判断条件和失败处理，保留原有业务规则。'],
  [GitCompareArrows,'更新规则','根据我提供的新规则更新当前 Skill，指出与旧规则冲突的地方，保留其他行为。'],
  [FileCode2,'升级版本','为下一版本增强异常处理和输入校验，保持原有输入输出兼容，并在说明里补充示例和变更摘要。'],
] as const;

function Suggestions({b, existing = false}: {b: SkillBuilder; existing?: boolean}) {
  return <div className="studio-home-suggestions sb-examples">
    {(existing ? improvements : examples).map(([Icon, label, prompt]) =>
      <button type="button" key={label} disabled={b.locked} onClick={() => {
        b.setInput(prompt);
        document.querySelector<HTMLTextAreaElement>('.sb-composer textarea')?.focus();
      }}><Icon/>{label}</button>)}
  </div>;
}

function SkillPicker({b}: {b: SkillBuilder}) {
  const client = useQueryClient();
  const [value, setValue] = useState('');
  const [search, setSearch] = useState('');
  const [page, setPage] = useState(1);
  useEffect(() => {
    const timer = setTimeout(() => {setPage(1); setSearch(value.trim());}, 250);
    return () => clearTimeout(timer);
  }, [value]);
  const list = useQuery(skillsQuery(client, search, 'all', page, 12));
  const pages = Math.ceil((list.data?.total ?? 0) / 12);
  return <div className="sb-picker">
    <label><Search/><Input type="search" placeholder="搜索已有 Skill" aria-label="搜索已有 Skill"
      value={value} onChange={e => setValue(e.target.value)}/></label>
    {list.isPending ? <p role="status">正在读取 Skills…</p> :
      list.isError ? <p role="alert">{errorText(list.error)}<Button onClick={() => void list.refetch()}>重新读取</Button></p> :
      !list.data.items.length ? <p>{search ? '没有匹配的 Skill' : '暂无可优化的 Skill，可以先创建一个。'}</p> :
      <div>{list.data.items.map(item =>
        <button key={item.id} disabled={b.locked || !item.canEdit || value.trim() !== search} onClick={() => b.open(item.id)}>
          {item.skillType === 'instruction' ? <FileText/> : <FileCode2/>}
          <span><strong>{item.name}</strong><small>{item.description || (item.skillType === 'script' ? '脚本型' : '指令型')}</small></span>
          <small>{item.publishedRevision !== '0' && 'v' + item.publishedRevision}
            {item.status !== 'published' && ' 草稿'}</small><ArrowRight/>
        </button>)}</div>}
    {pages > 1 && <footer>
      <Button aria-label="上一页" size="icon" disabled={page === 1} onClick={() => setPage(page - 1)}><ChevronLeft/></Button>
      {page} / {pages}
      <Button aria-label="下一页" size="icon" disabled={page === pages} onClick={() => setPage(page + 1)}><ChevronRight/></Button>
    </footer>}
  </div>;
}

function Start({b}: {b: SkillBuilder}) {
  const [existing, setExisting] = useState(false);
  return <div className="sb-start">
    <section className="ab-hero">
      <div className="sb-switch" aria-label="选择创建方式">
        <button aria-pressed={!existing} disabled={b.locked} onClick={() => setExisting(false)}><Sparkles/>新建 Skill</button>
        <button aria-pressed={existing} disabled={b.locked} onClick={() => setExisting(true)}><Workflow/>优化已有 Skill</button>
      </div>
      <h1>{existing ? '选择要优化的 Skill' : '你想创建什么 Skill？'}</h1>
      <p>{existing ? '从当前草稿或已发布版本开始，预览修改后再保存。' : '描述任务，或直接添加物料。助手会生成可预览的 Skill 文件。'}</p>
      {existing ? <SkillPicker b={b}/> : <>
        <div className="creation-stage">
          <div className="creation-scene"><CreationOrbit/><CreationBear/></div>
          <SkillComposer b={b} initial/>
        </div>
        <Suggestions b={b}/>
        <p className="sb-formats">可添加文本、代码、DOCX、XLSX、PDF、图片和 ZIP。需求与物料文字会发给所选模型。</p>
      </>}
    </section>
  </div>;
}

function Conversation({b}: {b: SkillBuilder}) {
  const log = useRef<HTMLDivElement>(null);
  const assistant = b.models.find(model => model.id === b.modelId);
  useLayoutEffect(() => {
    if (log.current) log.current.scrollTop = log.current.scrollHeight;
  }, [b.turns.length, b.busy, b.mobileView, b.live?.key, b.live?.reply, b.live?.records]);
  return <section className="sb-chat ab-chat" aria-label="创建对话">
    <header><MessageSquareText/>需求沟通
      <small title={assistant?.model}>创建助手 · {assistant?.name ?? '未选择模型'}</small>
    </header>
    <div className="sb-messages ab-log" ref={log} role="log">
      {b.base && !b.turns.length && !b.live && <>
        <p>已读取「{b.base.name}」{b.base.status === 'published' ? '的发布版本 v' + b.base.publishedRevision : '的当前草稿'}。
          想改进哪一步？可以直接告诉我，或附上新规则和样例。</p>
        <Suggestions b={b} existing/>
      </>}
      {b.turns.map(turn => <SkillTurn key={turn.requestKey} turn={turn}/>)}
      <LiveSkillTurn b={b}/>
    </div>
    <SkillComposer b={b}/>
    <p className="sb-note">需求、物料文字和当前 Skill 的相关文本会发给所选模型。</p>
  </section>;
}

function Workspace({b, onHref}: {b: SkillBuilder; onHref: (href: string) => void}) {
  const {doc, base, proposal} = b;
  const live = b.pending || b.live?.failed ? undefined : b.live;
  const [view, setView] = useState<{key:string; original:boolean}>();
  const original = !!doc && !!live && (view?.key === live.key ? view.original : !live.preview);
  const published = base && /^[1-9][0-9]*$/.test(base.publishedRevision) ? base.publishedRevision : '';
  const label = proposal ? '待确认' : base?.status === 'published' ? '已发布 v' + base.publishedRevision : '已保存草稿';
  return <>
    <div className="sb-switch sb-mobile">
      <button aria-pressed={b.mobileView === 'chat'} onClick={() => b.setMobileView('chat')}>对话</button>
      <button aria-pressed={b.mobileView === 'preview'} onClick={() => b.setMobileView('preview')}>预览与验证</button>
    </div>
    <div className="sb-grid" data-view={b.mobileView}>
      <Conversation b={b}/>
      <section className="sb-output" aria-label="Skill 草稿">
        {live && <LiveSkillPreview key={live.key} live={live} original={original}
          onOriginal={doc ? show => setView({key:live.key,original:show}) : undefined}/>}
        {!doc && !live && <div className="sb-empty">
          <FileText/>
          <p>{b.live?.failed ? '本轮生成未完成，修改需求后可再次发送。' : b.pending ? '核对原请求后再显示预览' :
            b.turns.length ? '补充对话中的问题后，生成的文件会显示在这里。' : '等待生成文件'}</p>
        </div>}
        {doc && <div className="sb-checked-view" hidden={!!live && !original}>
          <header>
            <button aria-pressed={!b.testing} onClick={() => b.setTesting(false)}><FileText/>文件预览</button>
            <button aria-pressed={b.testing} onClick={() => b.setTesting(true)}><FlaskConical/>{b.script ? '沙箱验证' : '文件检查'}</button>
            <span className="rw-spacer"/><small>{label}</small>
          </header>
          {b.testing ? <SkillChecks b={b}/> : <SkillPreview document={doc} baseline={proposal && base}/>}
          {!!b.validation && !b.testing && !b.validation.valid &&
            <button className="sb-problem sb-review" onClick={() => b.setTesting(true)}>查看文件检查与发布条件 <ArrowRight/></button>}
          {b.script && !b.testing && !b.policy && !b.policies.isPending && !b.validation &&
            <button className="sb-review" onClick={() => b.setTesting(true)}>配置脚本执行策略 <ArrowRight/></button>}
          <footer>
            {base && <Button size="sm" variant="ghost" disabled={b.locked}
              onClick={() => onHref(studioHref('P13', {resource:base.id}))}>查看详情</Button>}
            {base && published && <Button size="sm" variant="ghost" disabled={b.locked}
              onClick={() => onHref(studioHref('evaluations', {
                mode:'skills', skillId:base.id, skillVersion:published,
                ...(base.status === 'published' ? {skillDigest:base.contentDigest} : {}),
              }))}>功能评测 · v{published}<ArrowRight/></Button>}
            <span className="rw-spacer"/>
            {proposal && <Button variant="default" disabled={b.locked} onClick={b.save}><Check/>确认保存草稿</Button>}
            {!proposal && base?.status !== 'published' && <Button variant="default" disabled={b.locked || !b.canPublish}
              onClick={() => b.setPublishOpen(true)}><Upload/>发布新版本</Button>}
          </footer>
        </div>}
      </section>
    </div>
    <Dialog open={b.publishOpen} onOpenChange={b.setPublishOpen}>
      <DialogContent className="rw-modal"><DialogTitle>发布 Skill 新版本</DialogTitle>
        <DialogDescription>确认发布「{base?.name}」的已保存草稿？系统将重新校验文件。已有 Agent 仍绑定原版本。</DialogDescription>
        <div className="rw-modal-actions"><Button onClick={() => b.setPublishOpen(false)}>取消</Button>
          <Button variant="default" disabled={b.locked || !b.canPublish} onClick={b.publish}>确认发布</Button></div>
      </DialogContent>
    </Dialog>
  </>;
}

const actions = {read:'读取 Skill', generate:'生成预览', save:'保存草稿并检查', publish:'发布版本', run:'运行脚本', validate:'检查文件'};
type PageProps = {onHref: (href: string) => void};

function ConversationPage({onHref, reset}: PageProps & {reset: () => void}) {
  const b = useSkillBuilder();
  const active = b.started || !!b.doc;
  const guard = useNavigationGuard(b.dirty, {
    title:'离开智能创建？', description:'离开后，本次对话、物料和未保存的预览将被清除。已提交的操作可能仍在进行，已保存的草稿和版本会保留。',
    stayLabel:'继续创建', leaveLabel:'确认离开',
  });
  function restart() {
    if (window.dispatchEvent(new CustomEvent('studio:before-navigate', {cancelable:true, detail:{proceed: reset}}))) reset();
  }
  return <section className="sb-page" aria-label="智能创建 Skill">
    <header className="sb-top">
      <Button variant="ghost" onClick={() => onHref('/skills')}><ArrowLeft/>返回 Skills</Button>
      <span aria-hidden="true">/</span><strong>智能创建</strong>
      {b.base && <small>{b.base.name}{b.base.publishedRevision !== '0' && ' · v' + b.base.publishedRevision}</small>}
      <span className="rw-spacer"/>
      {active && <Button disabled={b.locked} onClick={restart}><Plus/>新对话</Button>}
    </header>
    {b.busy && (b.busy !== 'generate' || b.pending) && <div className="sb-banner" role="status"><LoaderCircle className="sb-spin"/>
      {b.pending ? '正在核对原请求…' : '正在' + actions[b.busy] + '…'}</div>}
    {b.notice && <div className="sb-banner sb-ok" role="status"><Check/>{b.notice}</div>}
    {(b.error || b.pending) && <div className="sb-banner sb-problem" role="alert">
      {b.error}{b.pending && <> 请勿重复提交。请求编号 {b.pending.key}
        <Button size="sm" disabled={!!b.busy} onClick={b.reconcile}>核对结果</Button></>}
      {b.reload && <Button size="sm" disabled={!!b.busy} onClick={() => b.open(b.reload)}>重新读取</Button>}
    </div>}
    {active ? <Workspace b={b} onHref={onHref}/> : <Start b={b}/>}
    {guard}
  </section>;
}

export default function SkillBuilderPage({onHref}: PageProps) {
  const [session, setSession] = useState(0);
  return <ConversationPage key={session} onHref={onHref} reset={() => setSession(n => n+1)}/>;
}
