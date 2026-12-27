import { useEffect, useLayoutEffect, useRef } from 'react';
import { ArrowUp, ArrowUpRight, Check, History, LoaderCircle, Palette, Sparkles } from 'lucide-react';
import { Select } from '@/shared/ui';
import { BuilderExecution } from '@/shared/ui/BuilderExecution';
import { chatModelLabel } from '@/shared/api/modelDefault';
import { CardThumbnailImage } from './CardReference';
import type { CardConversation, CardTurn, Draft } from './hooks/useCardConversation';
import '@/features/studio/builder/builder.css';
import './styles/card-assistant.css';

const starters = [
  ['设计一张会员卡', '设计一张深墨绿会员卡，突出可用积分和会员等级，底部放一个兑换权益的按钮。'],
  ['制作数据周报', '设计一张经营周报卡片，用柱状图展示近七天营收，下面展示订单数、客单价和复购率。'],
  ['创建物流进度卡', '制作一张浅蓝色物流卡片，展示配送进度、预计到达时间和查看物流按钮。'],
];
const tweaks = [
  ['突出关键数据', '放大核心数字，次要信息使用浅色小字，保留原有交互。'],
  ['调整配色', '换成松绿色和暖白色，增加柔和的层次，保留布局和数据。'],
  ['适配手机', '优化窄屏排版，缩短文案，确保按钮易于点击。'],
];

function Question({message, showImage}: {
  message: Pick<CardTurn, 'images' | 'text'>; showImage: (image: File) => void;
}) {
  return <div className="cd-question" aria-label="我的消息">
    {!!message.images.length && <div className="cd-message-images">{message.images.map((file, i) =>
      <button key={i} onClick={() => showImage(file)} type="button" title="在中间查看原图">
        <CardThumbnailImage file={file} />
      </button>)}</div>}
    <p>{message.text}</p>
  </div>;
}

export function CardAssistant({chat, onHref, onRestore, showImage, current}: {
  chat: CardConversation;
  onHref: (href: string) => void;
  onRestore: (version: Draft) => void;
  showImage: (image: File) => void;
  current?: Draft;
}) {
  const {models, choices, selected, available, text, setText, canSend, pending, locked, reference, uncertain, hasCard} = chat;
  const log = useRef<HTMLDivElement>(null);
  const editor = useRef<HTMLTextAreaElement>(null);
  const composing = useRef(false);
  const refocus = useRef(false);
  useEffect(() => {
    if (locked || !refocus.current) return;
    refocus.current = false;
    if (document.activeElement === document.body) editor.current?.focus({preventScroll: true});
  }, [locked]);
  useEffect(() => {
    if (log.current) log.current.scrollTop = log.current.scrollHeight;
  }, [chat.turns, pending, reference.status, uncertain]);
  useLayoutEffect(() => {
    const input = editor.current;
    if (!input) return;
    input.style.height = 'auto';
    input.style.height = Math.min(input.scrollHeight, 136) + 'px';
  }, [text, pending]);
  const sendLabel = uncertain ? '核对生成结果' : '发送消息';
  return <aside className="cd-assistant" aria-label="卡片设计助手">
    <header className="cd-panel-head cd-assistant-head">
      <strong><Sparkles />AI 助手</strong>
    </header>
    <div className="cd-conversation" ref={log} role="log" aria-label="卡片设计对话" aria-live="polite">
      {models.isSuccess && !choices.length && <p className="cd-no-model">暂时没有可用的对话模型。
        <button type="button" onClick={() => onHref('/models')}>前往模型管理</button></p>}
      {!chat.turns.length && !pending && <div className="cd-ideas">
        <strong>{hasCard ? '想怎样调整这张卡片？' : '想做一张什么卡片？'}</strong>
        <p>描述需求，或粘贴参考图和 JSON 数据。</p>
        <div>{(hasCard ? tweaks : starters).map(([label, question]) =>
          <button key={label} type="button" disabled={locked || uncertain || !available}
            title={available ? question : '请先选择生成模型'}
            onClick={() => void chat.send(question)}><ArrowUpRight />{label}</button>)}</div>
      </div>}
      {chat.turns.map(turn => {
        const {result, version} = turn;
        return <div className="cd-exchange" key={turn.id}>
          <Question message={turn} showImage={showImage} />
          <div className="cd-answer">
            <span className="cd-bot"><Sparkles /></span>
            <div><strong>卡片设计助手</strong>
              <BuilderExecution finished steps={turn.steps} />
              <p>{turn.summary}</p>
              {result && <div className="cd-version"><Palette />第 {version} 版
                {result === current ? <span><Check />当前预览</span> : <button type="button"
                  aria-label={'恢复第 ' + version + ' 版'} disabled={locked || uncertain}
                  onClick={() => onRestore(result)}><History />恢复此版</button>}
              </div>}
            </div>
          </div>
        </div>;
      })}
      {pending && <>
        <Question message={pending} showImage={showImage} />
        <div role="status" className="cd-thinking"><LoaderCircle />{reference.status ||
          (uncertain ? '正在核对生成结果…' : hasCard ? '正在调整卡片…' : '正在设计卡片…')}</div>
      </>}
    </div>
    <div className="cd-compose-area">
      {uncertain && <div className="cd-confirm"><span>上次结果待确认</span>
        <button type="button" disabled={locked} onClick={chat.abandon}>放弃核对上次请求</button></div>}
      <form className="ab-composer cd-composer" onSubmit={event => {
        event.preventDefault();
        if (!canSend) return;
        refocus.current = event.currentTarget.contains(document.activeElement);
        void chat.send();
      }}>
        {!pending && reference.previews}
        <textarea className="cd-prompt" ref={editor} aria-label={hasCard ? '修改要求' : '卡片需求'} rows={2}
          placeholder={hasCard ? '继续修改，或粘贴新的 JSON 数据…' : '描述卡片需求，粘贴图片或 JSON…'}
          disabled={locked || uncertain} value={pending ? '' : text} onChange={e => setText(e.target.value)}
          onCompositionStart={() => {composing.current = true;}} onCompositionEnd={() => {composing.current = false;}}
          onKeyDown={e => {
            if (e.key !== 'Enter' || e.shiftKey || composing.current || e.nativeEvent.isComposing || e.keyCode === 229) return;
            e.preventDefault();
            if (!e.repeat) e.currentTarget.form?.requestSubmit();
          }} />
        <div className="cd-compose-actions">
          {reference.control}
          <div className="ab-model">
            {models.isError && !choices.length ?
              <button className="cd-model-retry" type="button" onClick={() => void models.refetch()}>
                <span role="alert">模型加载失败</span> · 重试
              </button> :
              <Select aria-label="选择生成模型" value={available ? selected : ''} disabled={locked || uncertain || !choices.length}
                onValueChange={chat.setSelection}>
                <option value="" disabled>{models.isPending ? '读取模型中…' : choices.length ? '选择模型' : '暂无可用模型'}</option>
                {choices.map(item => <option key={item.id} value={item.id}>{chatModelLabel(item.name, item.model)}</option>)}
              </Select>}
          </div>
          <button type="submit" className="ab-send cd-generate" aria-label={sendLabel} title={sendLabel}
            disabled={!canSend}>
            {locked ? <LoaderCircle /> : uncertain ? <History /> : <ArrowUp />}
          </button>
        </div>
      </form>
      {reference.hasImage ? <small>图片将存入私有附件并交给视觉模型分析</small> :
        /[{[]/.test(text) && <small>数据样例会随卡片发布，请先脱敏</small>}
    </div>
  </aside>;
}
