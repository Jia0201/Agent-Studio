import {useCallback, useEffect, useLayoutEffect, useRef, useState, type RefObject} from 'react';
import {useQuery, useQueryClient} from '@tanstack/react-query';
import {
  ArrowRight, BookOpenCheck, Braces, Check, ChevronRight, FileCode2, FileText,
  GitCompareArrows, ListChecks, LoaderCircle, MessageSquareText, Plus, Search, Upload, Workflow,
} from 'lucide-react';
import {Button, Dialog, DialogContent, DialogDescription, DialogTitle, Input, StudioQueryError} from '@/shared/ui';
import {defaultPageSize, DirectoryPagination} from '@/shared/ui/DirectoryPagination';
import {SkillTurn} from './SkillRun';
import {skillStatus, skillSubtitle} from '../lib/skillPresentation';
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
  [Braces,'用脚本校验数据','创建一个 Skill，提供 Python 脚本检查 JSON 中的订单号和金额，拒绝空订单号和负金额，输出校验结果与原因。'],
] as const;
const improvements = [
  [Workflow,'优化流程','梳理当前执行流程，合并重复步骤，补充必要的判断条件和失败处理，保留原有业务规则。'],
  [GitCompareArrows,'更新规则','根据我提供的新规则更新当前 Skill，指出与旧规则冲突的地方，保留其他行为。'],
  [FileCode2,'升级版本','为下一版本增强异常处理和输入校验，保持原有输入输出兼容，并在说明里补充示例和变更摘要。'],
] as const;

function Suggestions({b, onOptimize}: {b: SkillBuilder; onOptimize?: () => void}) {
  return <div className="studio-home-suggestions sb-examples">
    {(onOptimize ? examples : improvements).map(([Icon, label, prompt]) =>
      <button type="button" key={label} disabled={b.shortcutBlocked} onClick={() => b.send(prompt)}
        title={b.materials.length ? '请先发送或移除物料' : '直接发送「' + prompt + '」'}><Icon/>{label}</button>)}
    {onOptimize && <button type="button" disabled={b.locked} onClick={onOptimize}><Workflow/>优化已有 Skill</button>}
  </div>;
}

function SkillPicker({b, input}: {b: SkillBuilder; input: RefObject<HTMLInputElement | null>}) {
  const client = useQueryClient();
  const [value, setValue] = useState('');
  const [search, setSearch] = useState('');
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState<number>(defaultPageSize);
  useEffect(() => {
    if (value.trim() === search) return;
    const timer = setTimeout(() => {setPage(1); setSearch(value.trim());}, 250);
    return () => clearTimeout(timer);
  }, [value, search]);
  const list = useQuery(skillsQuery(client, search, page, pageSize));
  return <section className="studio-home-section sb-picker" aria-label="选择要优化的 Skill">
    <header>
      <h2>我的 Skills</h2>
      <label className="studio-search-field"><Search/>
        <Input ref={input} type="search" placeholder="搜索要优化的 Skill…" aria-label="搜索已有 Skill"
          value={value} onChange={e => setValue(e.target.value)}/>
      </label>
    </header>
    <div className="sb-picker-results" key={page + '-' + pageSize}>
      {list.isPending ? <div className="studio-resource-state" role="status">正在读取 Skills…</div> :
        list.isError ? <StudioQueryError error={list.error} retry={() => list.refetch()} busy={list.isFetching}/> :
        !list.data.items.length ? <div className="studio-empty-inline" role="status">
          <p>{search ? '没有匹配的 Skill' : '暂无可优化的 Skill，可以先创建一个。'}</p>
        </div> :
        <div className="studio-home-directory sb-picker-list">
          {list.data.items.map(item =>
            <button key={item.id} type="button" className="studio-resource-row"
              disabled={b.locked || !item.canEdit || value.trim() !== search} onClick={() => b.open(item.id)}>
              <span className="studio-resource-icon"><FileText/></span>
              <span className="studio-resource-name">
                <strong title={item.name}>{item.name}</strong>
                <small title={item.description}>{[skillSubtitle(item),item.description].filter(Boolean).join(' · ')}</small>
              </span>
              <span className="studio-resource-status" data-status={item.status}>{skillStatus[item.status]}</span>
              <ChevronRight aria-hidden="true"/>
            </button>)}
        </div>}
    </div>
    <DirectoryPagination label="已有 Skill" page={page} pageSize={pageSize} total={list.data?.total ?? 0}
      loading={list.isFetching} error={list.error ? errorText(list.error) : undefined}
      onPage={setPage} onPageSize={size => {setPage(1); setPageSize(size);}}/>
  </section>;
}

function Start({b}: {b: SkillBuilder}) {
  const search = useRef<HTMLInputElement>(null);
  return <div className="studio-home sb-start">
    <div className="studio-home-dashboard">
      <section className="studio-home-hero ab-hero" aria-label="新建 Skill">
        <h1>Skill 创建助手</h1>
        <p>描述任务或添加物料，生成新 Skill，也可以通过对话优化已有 Skill。</p>
        <div className="creation-stage">
          <div className="creation-scene"><CreationOrbit home/><CreationBear home maxTravel={32}/></div>
          <SkillComposer b={b} initial/>
        </div>
        <Suggestions b={b} onOptimize={() => {
          search.current?.focus();
          search.current?.scrollIntoView?.({block:'center'});
        }}/>
        <p className="sb-formats">支持文本、代码、DOCX、XLSX、PDF、图片和 ZIP。</p>
      </section>
      <SkillPicker b={b} input={search}/>
    </div>
  </div>;
}

function Conversation({b}: {b: SkillBuilder}) {
  const log = useRef<HTMLDivElement>(null);
  const assistant = b.models.find(model => model.id === b.modelId);
  const following = useRef(true);
  const followReply = useCallback(() => {
    if (log.current && following.current) log.current.scrollTop = log.current.scrollHeight;
  }, []);
  useLayoutEffect(() => {
    if (b.live?.key) following.current = true;
  }, [b.live?.key]);
  const latestFile = b.live?.preview?.files.at(-1);
  useLayoutEffect(followReply, [followReply, b.turns, b.mobileView, b.live?.key, b.live?.records, b.live?.agentSteps,
    latestFile?.path, latestFile?.complete]);
  // Keep the same keyed row when the verified receipt replaces a streaming preview.
  const turns = b.live ? [...b.turns, b.live] : b.turns;
  return <section className="sb-chat ab-panel ab-chat" aria-label="创建对话">
    <header><MessageSquareText/>需求沟通
      <small title={assistant?.model}>创建助手 · {assistant?.name ?? '未选择模型'}</small>
    </header>
    <div className="sb-messages ab-log" ref={log} role="log" onScroll={({currentTarget: el}) => {
      following.current = el.scrollHeight - el.clientHeight - el.scrollTop < 40;
    }}>
      {b.base && !b.turns.length && !b.live && <Suggestions b={b}/>}
      {turns.map(turn => <SkillTurn key={'requestKey' in turn ? turn.requestKey : turn.key} turn={turn}
        paused={turn === b.live && !!b.pending} onReveal={followReply}/>)}
    </div>
    <SkillComposer b={b}/>
  </section>;
}

function Workspace({b, onHref}: {b: SkillBuilder; onHref: (href: string) => void}) {
  const {base, proposal, review} = b;
  const doc = review?.document ?? b.doc;
  const live = b.pending || b.live?.failed ? undefined : b.live;
  const [view, setView] = useState<{key:string; original:boolean}>();
  const original = !!doc && !!live && (view?.key === live.key ? view.original : !live.preview);
  const published = base && /^[1-9][0-9]*$/.test(base.publishedRevision) ? base.publishedRevision : '';
  const label = review ? '待确认修改' : proposal ? '待保存' : base?.status === 'published' ? '已发布 v' + base.publishedRevision : '已保存草稿';
  return <>
    <div className="ab-switch sb-mobile">
      <button aria-pressed={b.mobileView === 'chat'} onClick={() => b.setMobileView('chat')}>对话</button>
      <button aria-pressed={b.mobileView === 'preview'} onClick={() => b.setMobileView('preview')}>预览</button>
    </div>
    <div className="sb-grid ab-split" data-view={b.mobileView}>
      <Conversation b={b}/>
      <section className="sb-output ab-panel ab-editor" aria-label="Skill 草稿">
        {live && <LiveSkillPreview key={live.key} live={live} original={original}
          onOriginal={doc ? show => setView({key:live.key,original:show}) : undefined}/>}
        {!doc && !live && <>
          <header className="sb-live-heading ab-editor-head"><strong><FileCode2/>实时预览</strong></header>
          <div className="sb-empty">
            <FileText/>
            <p>{b.live?.failed ? '本轮生成未完成，修改需求后可再次发送。' : b.pending ? '核对原请求后再显示预览' :
              b.turns.length ? '补充对话中的问题后，生成的文件会显示在这里。' : '等待生成文件'}</p>
          </div>
        </>}
        {doc && <div className="sb-checked-view" hidden={!!live && !original}>
          <header className="sb-live-heading ab-editor-head">
            <strong><FileText/>文件预览</strong>
            <small className="ab-state" data-dirty={!!proposal || !!review}>{label}</small>
          </header>
          <SkillPreview document={doc} baseline={review ? b.doc : proposal && base}/>
          {!review && b.validation?.valid === false && <SkillChecks b={b}/>}
          {review ? <footer>
            <span className="rw-spacer"/>
            <Button disabled={b.blocked} onClick={() => b.decide('reject')}>拒绝</Button>
            <Button variant="default" disabled={b.blocked} onClick={() => b.decide('approve')}><Check/>确认修改</Button>
          </footer> : <footer>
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
          </footer>}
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

const actions = {decide:'核对修改', read:'读取 Skill', generate:'生成预览', save:'保存草稿并检查', publish:'发布版本', validate:'检查文件'};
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
  return <section className={active ? 'sb-page ab-workspace' : 'sb-page'} aria-label="智能创建 Skill">
    {active && <header className="sb-top ab-toolbar">
      <strong>智能创建</strong>
      {b.base && <small>{b.base.name}{b.base.publishedRevision !== '0' && ' · v' + b.base.publishedRevision}</small>}
      <span className="rw-spacer"/>
      <Button disabled={b.locked} onClick={restart}><Plus/>新对话</Button>
    </header>}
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
