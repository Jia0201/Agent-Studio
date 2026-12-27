import {useLayoutEffect, useRef, useState} from 'react';
import {ArrowUp, FileText, Hand, LoaderCircle, Paperclip, ShieldCheck, X, Zap} from 'lucide-react';
import {Button, Dialog, DialogContent, DialogDescription, DialogTitle, Select, Tooltip} from '@/shared/ui';
import {ModePicker} from '@/shared/ui/ModePicker';
import {modes} from '@/features/studio/builder/session';
import {chatModelLabel} from '@/shared/api/modelDefault';
import {errorText} from '@/shared/api/client';
import {accept, addMaterials, checkMaterials} from './materials';
import type {SkillBuilder} from './useSkillBuilder';

const draftModes = {
  auto: {...modes.auto, icon: Zap},
  smart: {...modes.smart, icon: ShieldCheck, help: '自动修改普通内容，新增或修改 Python 脚本前先确认'},
  step: {...modes.step, icon: Hand},
};

export function SkillComposer({b, initial = false}: {b: SkillBuilder; initial?: boolean}) {
  const file = useRef<HTMLInputElement>(null);
  const input = useRef<HTMLTextAreaElement>(null);
  const [issue, setIssue] = useState('');
  const [edit, setEdit] = useState<{index: number; text: string}>();
  const [drag, setDrag] = useState(false);
  useLayoutEffect(() => {
    const el = input.current;
    if (el) {
      el.style.height = 'auto';
      el.style.height = Math.min(el.scrollHeight, 148) + 'px';
    }
  }, [b.input, !!b.live]);

  async function add(files: File[]) {
    if (b.locked || !files.length) return;
    setIssue('');
    b.setReading(true);
    try { b.setMaterials(await addMaterials(b.materials, files)); }
    catch (error) { setIssue(errorText(error)); }
    finally { b.setReading(false); }
  }
  const canSend = !b.locked && !!b.modelId && !b.index.isError && (!!b.input.trim() || !!b.materials.length);
  return <>
    <form className={'ab-composer sb-composer' + (initial ? ' ab-initial' : '') + (drag ? ' sb-drag' : '')}
      onDragOver={e => {e.preventDefault(); if (!b.locked) setDrag(true);}}
      onDragLeave={() => setDrag(false)}
      onDrop={e => {e.preventDefault(); setDrag(false); void add([...e.dataTransfer.files]);}}
      onSubmit={e => {e.preventDefault(); if (canSend) {setIssue(''); b.send();}}}>
      {!!b.materials.length && <div className="sb-files">{b.materials.map((m, i) =>
        <span key={m.name}>
          <button type="button" aria-label={'查看物料 ' + m.name} title={m.name} disabled={b.locked}
            onClick={() => {setIssue(''); setEdit({index:i, text:m.content});}}>
            <FileText/><span>{m.name}</span>
          </button>
          <button type="button" aria-label={'移除物料 ' + m.name} disabled={b.locked}
            onClick={() => {setIssue(''); b.setMaterials(b.materials.filter((_, j) => i !== j));}}><X/></button>
        </span>)}</div>}
      <textarea ref={input} autoFocus aria-label="Skill 需求" maxLength={4000} disabled={b.locked} rows={2}
        placeholder={initial ? '例如，根据附件中的报销制度创建一个审核 Skill，列出缺失的材料' :
          b.review ? '请先确认或拒绝本轮修改' : b.live ? '创建助手回复中…' :
          b.turns.length ? '继续补充要求，或添加新的物料…' :
          b.base ? '描述想优化的步骤、更新的规则或新版本的要求…' : '描述你想创建的 Skill，或添加物料…'}
        value={b.live ? '' : b.input} onChange={e => b.setInput(e.target.value)}
        onKeyDown={e => {
          if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing && e.keyCode !== 229) {
            e.preventDefault();
            e.currentTarget.form?.requestSubmit();
          }
        }}/>
      {issue && !edit && <small role="alert">{issue}</small>}
      {b.reading && <small role="status">正在本地读取物料，图片识别可能需要一些时间…</small>}
      <div className="sb-compose-actions">
        <input type="file" hidden ref={file} accept={accept} multiple aria-label="选择物料"
          onChange={e => {void add(Array.from(e.target.files ?? [])); e.target.value = '';}}/>
        <div className="sb-compose-options">
          <Tooltip content="每份最多 10 MiB、16,000 字，最多 6 份，共 24,000 字">
            <button type="button" className={initial ? 'sb-attach' : 'ab-icon'} aria-label="添加物料"
              disabled={b.locked || b.materials.length >= 6} onClick={() => file.current?.click()}>
              <Paperclip/>{initial && <span>添加物料</span>}
            </button>
          </Tooltip>
          <ModePicker mode={b.mode} onChange={b.selectMode} disabled={b.locked || b.index.isPending}
            choices={draftModes} title="修改方式" hideTitle/>
          {b.models.length > 0 && <div className="ab-model">
            <Select aria-label="创建助手模型" value={b.modelId} disabled={b.locked} onValueChange={b.selectModel}>
              {!b.modelId && <option value="" disabled>选择模型</option>}
              {b.models.map(m => <option key={m.id} value={m.id}>{chatModelLabel(m.name, m.model)}</option>)}
            </Select>
          </div>}
        </div>
        <button className="ab-send" type="submit" aria-label="发送要求" disabled={!canSend}>
          {b.busy === 'generate' ? <LoaderCircle className="sb-spin"/> : <ArrowUp/>}
        </button>
      </div>
    </form>
    {b.index.isPending ? <p className="sb-note" role="status">正在读取助手模型…</p> :
      b.index.isError || !b.models.length ? <p className="sb-note" role="alert">
        {b.index.isError ? '读取模型失败。' : '当前空间没有可用的对话模型。'}
        <Button size="sm" onClick={() => void b.index.refetch()}>刷新模型</Button></p>
      : !b.modelId ? <p className="sb-note">请先选择创建助手使用的模型。</p> : null}
    <Dialog open={!!edit} onOpenChange={open => {if (!open) {setEdit(undefined); setIssue('');}}}>
      {edit && <DialogContent className="rw-modal sb-material-modal">
        <DialogTitle>{b.materials[edit.index].name}</DialogTitle>
        <DialogDescription>发送前请校对文字并移除敏感信息。修改仅作用于本次对话。</DialogDescription>
        <textarea aria-label="物料文字" maxLength={16000} value={edit.text} onChange={e => setEdit({...edit, text: e.target.value})}/>
        {issue && <small role="alert">{issue}</small>}
        <div className="rw-modal-actions"><span>{edit.text.length} / 16000</span>
          <Button onClick={() => {setEdit(undefined); setIssue('');}}>取消</Button>
          <Button variant="default" onClick={() => {
            const changed = b.materials.map((item, i) => i === edit.index ? {...item, content: edit.text} : item);
            try { checkMaterials(changed); b.setMaterials(changed); setEdit(undefined); setIssue(''); }
            catch (error) {setIssue(errorText(error));}
          }}>确认修改</Button></div>
      </DialogContent>}
    </Dialog>
  </>;
}
