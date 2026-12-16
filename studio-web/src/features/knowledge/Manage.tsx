import { useState } from 'react';
import { FileText, UploadCloud, X } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, Input, Textarea } from '@/shared/ui';
import { useEditorGuard } from '@/features/studio/useNavigationGuard';
import { bases, basePath, docPath, useRequest, type Base, type Doc } from './api';

type Modal = {onClose: () => void};
export const prettySize = (size: number) => size < 1024 ? size + ' B' :
  size < 1048576 ? (size / 1024).toFixed(1) + ' KiB' : (size / 1048576).toFixed(1) + ' MiB';

export function CreateDialog({onClose, onSuccess}: Modal & {
  onSuccess: (base: Base) => void;
}) {
  const [name, setName] = useState('');
  const [description, setDescription] = useState('');
  const create = useRequest<Base>();
  const {guard, requestLeave} = useEditorGuard(!create.unknown && !!(name || description));
  const locked = create.pending || create.unknown;
  const close = () => { if (!create.pending) requestLeave(onClose); };
  return <>
    <Dialog open onOpenChange={open => { if (!open) close(); }}>
      <DialogContent className="kb-modal">
        <header><div><DialogTitle>新建知识库</DialogTitle>
          <DialogDescription>同一租户下的所有工作空间均可查看。创建者及原空间管理员可维护资料。</DialogDescription></div>
          <Button size="icon" aria-label="关闭" variant="ghost" onClick={close} disabled={create.pending}><X/></Button>
        </header>
        <form onSubmit={async e => {
          e.preventDefault();
          if (locked || !name.trim()) return;
          const result = await create.submit(bases, {name: name.trim(), description: description.trim()});
          if (result) onSuccess(result);
        }}>
          <label>知识库名称<Input autoFocus aria-label="知识库名称" required maxLength={80} placeholder="例如，售后政策"
            disabled={locked} value={name} onChange={e => setName(e.target.value)}/></label>
          <label>描述<Textarea aria-label="描述" maxLength={500} placeholder="这份资料适用于哪些问题？" rows={3}
            disabled={locked} value={description} onChange={e => setDescription(e.target.value)}/></label>
          {create.error && <p role="alert">{create.error}</p>}
          <footer><Button onClick={close} disabled={create.pending}>取消</Button>
            <Button type="submit" variant="default" disabled={locked || !name.trim()}
              loading={create.pending} loadingLabel="正在创建…">创建</Button></footer>
        </form>
      </DialogContent>
    </Dialog>
    {guard}
  </>;
}

const accept = '.txt,.md,.csv,.pdf,.docx';
export function fileProblem(file: Pick<File, 'name'|'size'>) {
  if (!/\.(txt|md|csv|pdf|docx)$/i.test(file.name)) return '文件格式不支持';
  if (file.name.length > 150) return '文件名超过 150 个字符';
  if (!file.size || file.size > 50 * 1024 * 1024) return '文件为空或超过 50 MiB';
  return '';
}

export function UploadDialog({base, initialFolder, onClose, onSuccess}: Modal & {
  base: Base; initialFolder: string; onSuccess: (folder: string) => void;
}) {
  const [folder, setFolder] = useState(initialFolder);
  const [files, setFiles] = useState<File[]>([]);
  const [progress, setProgress] = useState('');
  const request = useRequest<Doc>();
  const {guard, requestLeave} = useEditorGuard(!request.unknown && !!(files.length || folder !== initialFolder));
  const busy = !!progress;
  const locked = busy || request.unknown;
  const close = () => { if (!busy) requestLeave(onClose); };
  const invalid = files.some(file => fileProblem(file));
  async function importFiles() {
    if (!files.length || locked || invalid) return;
    for (let i = 0; i < files.length; i++) {
      const file = files[i];
      setProgress((i + 1) + ' / ' + files.length);
      const result = await request.upload(basePath(base.id) + '/documents', file, folder);
      if (!result) { setProgress(''); return; }
      setFiles(files.slice(i + 1));
      onSuccess(result.folder);
    }
    onClose();
  }
  return <>
    <Dialog open onOpenChange={open => {if (!open) close();}}>
      <DialogContent className="kb-modal">
        <header><div><DialogTitle>导入文档</DialogTitle>
          <DialogDescription>{base.name} · 全租户可读</DialogDescription></div>
          <Button size="icon" variant="ghost" onClick={close} disabled={busy} aria-label="关闭"><X/></Button>
        </header>
        <form onSubmit={e => {e.preventDefault(); void importFiles();}}>
          <label>文档目录<Input aria-label="文档目录" disabled={locked} placeholder="留空放入根目录，或输入目录路径" value={folder} maxLength={180}
            onChange={e => setFolder(e.target.value)}/></label>
          <label className="kb-drop" onDragOver={e => e.preventDefault()} onDrop={e => {
            e.preventDefault();
            if (!locked) { setFiles([...e.dataTransfer.files]); request.reset(); }
          }}><UploadCloud/><strong>点击选择或拖入文件</strong>
            <small>TXT、Markdown、CSV、文字型 PDF、DOCX · 每份不超过 50 MiB</small>
            <small>解析文本量和索引容量另有限制，超限时请拆分文档。</small>
            <input type="file" accept={accept} multiple aria-label="导入文档文件" disabled={locked} onChange={e => {
              setFiles([...e.target.files ?? []]); e.target.value=''; request.reset();
            }}/>
          </label>
          {!!files.length && <ul className="kb-files">{files.map((f,i) => <li key={i}>
            <FileText/><span>{f.name}</span><small role={fileProblem(f) ? 'alert' : undefined}>{fileProblem(f) || prettySize(f.size)}</small>
            <Button variant="ghost" size="icon" aria-label={'移除 ' + f.name} disabled={locked}
              onClick={() => { setFiles(files.filter((_,n) => n !== i)); request.reset(); }}><X/></Button>
          </li>)}</ul>}
          {request.error && <p role="alert">{request.error} 请核对列表中尚未导入的文档。</p>}
          <footer><Button onClick={close} disabled={busy}>取消</Button>
            <Button variant="default" type="submit" disabled={locked || !files.length || invalid}
              loading={busy} loadingLabel={'导入中 ' + progress}>开始导入</Button></footer>
        </form>
      </DialogContent>
    </Dialog>
    {guard}
  </>;
}

export function DeleteDialog({base, doc, onClose, onSuccess}: Modal & {
  base: Base; doc?: Doc; onSuccess: () => void;
}) {
  const request = useRequest<{deleted:boolean}>();
  const kind = doc ? '文档' : '知识库';
  return <Dialog open onOpenChange={open => {if (!open && !request.pending) onClose();}}>
    <DialogContent className="kb-modal">
      <DialogTitle>删除{kind}？</DialogTitle>
      <DialogDescription>将删除「{doc?.name || base.name}」{!doc && '及库内文档'}，已挂载的智能体将无法再检索这些内容。历史引用也可能无法打开。</DialogDescription>
      {request.error && <p role="alert">{request.error}</p>}
      <footer><Button onClick={onClose} disabled={request.pending}>取消</Button>
        <Button className="kb-remove" disabled={request.pending || request.unknown} loading={request.pending} loadingLabel="删除中…" onClick={async () => {
          const result = await request.submit(doc ? docPath(base.id,doc.id) : basePath(base.id), undefined, 'DELETE');
          if (result?.deleted) onSuccess();
        }}>确认删除</Button></footer>
    </DialogContent>
  </Dialog>;
}
