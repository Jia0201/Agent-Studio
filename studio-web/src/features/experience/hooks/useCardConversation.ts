import { useEffect, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  a2uiGenerateCardRequestSchema, type A2uiCardGuide, type A2uiCardDesign, type A2uiGenerateCardRequest,
} from '@agent-studio/contracts/a2ui';
import { generateA2uiCard, readA2uiCardGeneration, type A2uiCardGenerationReceipt } from '@/shared/api/a2uiApi';
import { isAgentStep } from '@/shared/api/builderEvents';
import { ApiError, type Actor } from '@/shared/api/client';
import { modelDefaultQuery } from '@/shared/api/modelDefault';
import { clientUuid } from '@/shared/lib/uuid';
import { useCardReference } from '../CardReference';
import { cardComponents, cardError, draftPreview, parseSample } from '../cardDraft';
import type { Sheet } from '../ManualCard';

export type Draft = Omit<A2uiCardGuide, 'sampleData'> & {
  sample: string;
  sheet?: Sheet;
  dataText?: string;
  // Version-specific design inputs stay out of the published card.
  context?: { brief?: string; images: File[]; goal: string };
};
type Preview = ReturnType<typeof draftPreview>;
type Message = { text: string; images: File[] };
export type CardTurn = Message & {
  id: string; result?: Draft; version?: number; summary: string; steps?: A2uiCardGenerationReceipt['agentSteps'];
};
type Discussion = { draft: Draft; context: NonNullable<Draft['context']>; sampleData?: A2uiGenerateCardRequest['sampleData'] };

// Keep free text and sample data in one composer. Only extract the JSON when submitting.
function messageParts(value: string) {
  const raw = value.trim();
  const fence = /`{3}(?:json)?\s*([{[].*?)`{3}/is.exec(raw);
  if (fence) return {text: raw.replace(fence[0], '').trim(), json: fence[1]};
  // A bracketed label such as [已完成] is prose, not a data array.
  const start = raw.search(/\{|\[(?=\s*(?:[\[{"\d\]-]|true|false|null|$))/);
  if (start === -1) return {text: raw};
  const end = raw.lastIndexOf(raw[start] === '{' ? '}' : ']');
  const json = end < start ? raw.slice(start) : raw.slice(start, end + 1);
  return {text: raw.replace(json, '').trim(), json};
}

function jsonSample(json: string) {
  // The card contract requires an object. Keep an array intact under a named field.
  const value = json.trim().startsWith('[') ? '{"items":' + json + '}' : json;
  return parseSample(value);
}

function summarize(before: Preview, after: Preview) {
  const nodes = cardComponents(after.messages);
  if (!before.messages.length) return `已生成卡片，共 ${nodes.size} 个组件。`;
  if (before.content === after.content) return '返回的卡片与当前预览一致。';
  const changed = [];
  if (JSON.stringify(before.design) !== JSON.stringify(after.design)) changed.push('样式');
  if (JSON.stringify([...cardComponents(before.messages)]) !== JSON.stringify([...nodes])) changed.push('组件');
  if (before.messages.filter(m => m.updateDataModel).map(m => JSON.stringify(m)).join() !==
      after.messages.filter(m => m.updateDataModel).map(m => JSON.stringify(m)).join()) changed.push('数据');
  return '已更新' + (changed.join('、') || '卡片') + '。';
}

type Options = {
  actor?: Actor; draft: Draft; changes: A2uiCardDesign; preview: Preview; allowed: string[];
  sample: ReturnType<typeof parseSample>; busy: boolean; invalid?: string;
  apply: (next: Draft) => void; warn: (message: string) => void;
};

export function useCardConversation({actor, draft, changes, preview, allowed, sample, busy, invalid, apply, warn}: Options) {
  const [text, setText] = useState('');
  const [turns, setTurns] = useState<CardTurn[]>([]);
  const [discussion, setDiscussion] = useState<Discussion>();
  // Restoring a version or replacing the preview also restores its own context.
  useEffect(() => setDiscussion(undefined), [draft.context, draft.a2uiJsonl]);
  const [pending, setPending] = useState<Message>();
  const [selection, setSelection] = useState('');
  // CardsPage keys the editor by workspace, user and card. A model switch starts a new runtime conversation.
  const conversation = useRef<{id: string; deploymentId: string} | null>(null);
  const [uncertain, setUncertain] = useState<{key: string; body: A2uiGenerateCardRequest; shortcut?: string}>();
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);
  const models = useQuery(modelDefaultQuery(actor));
  const choices = models.data?.models ?? [];
  const selected = selection || models.data?.deploymentId || (choices.length === 1 ? choices[0].id : '');
  const available = choices.some(item => item.id === selected);
  const reference = useCardReference(actor, selected, busy || !!pending || !!uncertain,
    json => setText(old => [old.trimEnd(), json.trim()].filter(Boolean).join('\n')));
  const locked = busy || !!pending || reference.busy;
  const hasCard = !!preview.content.trim();
  const canSend = !locked && available && !!(text.trim() || reference.hasImage || Object.keys(changes).length || uncertain);

  async function send(shortcut?: string) {
    if (request.current || locked || !available || (shortcut && uncertain)) return;
    // A suggestion is its own turn. Never submit the unfinished message or its attachments.
    const suggestion = uncertain?.shortcut ?? shortcut;
    const outgoing = suggestion ?? text;
    const useImages = !suggestion && reference.hasImage;
    const message = messageParts(outgoing);
    const attached = message.json !== undefined;
    const carried = discussion?.draft.sample === draft.sample && discussion.draft.sheet === draft.sheet
      ? discussion.sampleData : undefined;
    const data = message.json !== undefined ? jsonSample(message.json) : carried ? { data: carried, error: '' } : sample;
    if (data.error) return warn(data.error);
    if (preview.error || invalid) return warn(invalid || '请先修正卡片源码。');
    const context = discussion?.context ?? draft.context;
    const description = draft.description.trim();
    const prompt = message.text || (useImages ? '按本轮参考图设计卡片' :
      attached ? '根据本轮 JSON 数据设计卡片' : '');
    if (!prompt && !Object.keys(changes).length && !uncertain)
      return warn('请描述卡片需求，或发送图片、JSON 数据。');
    const intent = prompt || '应用当前配置并优化布局';
    const scenario = hasCard ? (description === context?.goal.slice(0, 500) ? context.goal : description || draft.name.trim() || intent)
      : context?.goal ?? [description, intent].filter(Boolean).join('\n');
    if (conversation.current?.deploymentId !== selected)
      conversation.current = {id: clientUuid(), deploymentId: selected};
    const design = { ...changes };
    // Manual block edits already live in currentJsonl. Avoid locking them over the next response.
    delete design.styles;
    const parsed = a2uiGenerateCardRequestSchema.safeParse({
      deploymentId: selected, category: draft.category, name: draft.name.trim() || undefined,
      conversationId: conversation.current.id,
      scenario: !hasCard && discussion ? intent : scenario,
      sampleData: attached || carried || draft.sheet || draft.sample.trim() ? data.data : undefined,
      currentJsonl: hasCard ? preview.content : undefined,
      instruction: hasCard ? intent : undefined,
      design: Object.keys(design).length ? design : undefined,
      referenceBrief: uncertain?.body.referenceBrief ?? context?.brief,
    });
    if (!parsed.success) return warn('请检查所选模型、JSON 数据和设计要求，文字最多 1500 字。');
    if (uncertain && JSON.stringify(parsed.data) !== JSON.stringify(uncertain.body))
      return warn('上次生成结果尚未确认，请先恢复上次输入核对，或明确放弃核对。');

    const key = uncertain?.key ?? clientUuid();
    // Keep the active deployment stable when the workspace default refreshes mid-conversation.
    setSelection(selected);
    const controller = new AbortController();
    request.current = controller;
    const sent = { text: outgoing.trim() || intent, images: useImages ? reference.files : [] };
    function clearSentInput() {
      if (suggestion) return;
      setText('');
      reference.clear();
    }
    setPending(sent);
    warn('');
    try {
      if (!uncertain && useImages) {
        try {
          parsed.data.referenceBrief = await reference.describe();
        } catch {
          // The reference hook owns the upload/analysis receipt and error.
          return;
        }
        if (controller.signal.aborted) return;
      }
      const result = uncertain
        ? await readA2uiCardGeneration(key, controller.signal)
        : await generateA2uiCard(parsed.data, key, controller.signal);
      if (controller.signal.aborted) return;
      setUncertain(undefined);
      const steps = result?.agentSteps;
      if (steps !== undefined && (!Array.isArray(steps) || steps.some((step, i) =>
        !isAgentStep(step) || (step.tool && step.tool !== 'load_skill_through_path') ||
        (i > 0 && BigInt(step.seq) <= BigInt(steps[i - 1].seq)))))
        return warn('助手返回的执行步骤无效，已保留原稿。');
      const nextContext = {
        images: useImages ? sent.images : context?.images ?? [],
        brief: parsed.data.referenceBrief,
        goal: scenario,
      };
      if (result?.reply !== undefined) {
        if (typeof result.reply !== 'string' || !result.reply.trim() || result.reply.length > 500 ||
          result.a2uiJsonl !== undefined || result.allowedComponents !== undefined)
          return warn('助手返回的对话内容无效，已保留原稿。');
        const summary = result.reply.trim();
        setDiscussion({draft, context: nextContext, sampleData: parsed.data.sampleData});
        setTurns(old => [...old, { ...sent, id: key, summary, steps }]);
        clearSentInput();
        return;
      }
      const jsonl = result?.a2uiJsonl;
      if (typeof jsonl !== 'string' || !jsonl.trim() || jsonl.length > 65536 ||
        !Array.isArray(result.allowedComponents) || !result.allowedComponents.every(name => typeof name === 'string'))
        return warn('助手返回的卡片内容无效，已保留原稿。');
      const next = draftPreview(jsonl, {}, allowed);
      if (next.error || next.blocked) return warn((next.error || '卡片包含未启用的组件。') + ' 已保留原稿。');
      const subject = (hasCard || discussion ? scenario : intent).split(/[，。！？、\n]/)[0] || scenario;
      const updated: Draft = {
        ...draft, name: draft.name.trim() || subject.slice(0, 24), description: description || scenario.slice(0, 500),
        a2uiJsonl: jsonl, dataText: undefined, sheet: undefined,
        sample: draft.sheet || attached || carried ? JSON.stringify(data.data, null, 2) : draft.sample,
        context: nextContext,
      };
      setTurns(old => [...old, { ...sent, id: key, result: updated, summary: summarize(preview, next), steps,
        version: old.filter(turn => turn.result).length + 1 }]);
      apply(updated);
      clearSentInput();
    } catch (cause) {
      if (controller.signal.aborted) return;
      if (uncertain && cause instanceof ApiError && cause.code === 'A2UI_GENERATION_NOT_FOUND') {
        warn('暂未查到回执。请稍后再次核对，系统不会自动重新生成。');
      } else if (!(cause instanceof ApiError) || cause.code === 'BUILDER_DELIVERY_RESULT_UNKNOWN' || (!cause.code && cause.status >= 500)) {
        setUncertain({ key, body: parsed.data, shortcut: suggestion });
        warn('生成结果尚未确认。可使用原请求核对，系统不会自动重新生成。');
      } else {
        setUncertain(undefined);
        warn(cardError(cause));
      }
    } finally {
      request.current = null;
      setPending(undefined);
    }
  }

  return {
    text, setText, reference, turns, pending, hasCard, send, locked, models, choices,
    selected, setSelection: (id: string) => {
      if (id !== selected) setDiscussion(undefined);
      setSelection(id);
    }, available, canSend, uncertain: !!uncertain, abandon: () => { setUncertain(undefined); warn(''); },
    dirty: !!(pending || uncertain || discussion || reference.hasImage || text),
  };
}
export type CardConversation = ReturnType<typeof useCardConversation>;
