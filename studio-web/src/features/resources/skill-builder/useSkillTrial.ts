import {useEffect, useMemo, useRef, useState} from 'react';
import {useQuery, useQueryClient} from '@tanstack/react-query';
import type {SkillDocument, SkillPreviewValidation, SkillSandboxReceipt} from '@agent-studio/contracts/skill-workspace';
import {ApiError, type Actor} from '@/shared/api/client';
import {clientUuid} from '@/shared/lib/uuid';
import {scriptPolicies} from '../api/skillApi';
import {draftDocument} from '../lib/skillFiles';
import * as service from './service';

type Request = {key: string; check: SkillPreviewValidation; document: SkillDocument};

/** Trial settings live only in the open workspace. They never affect the saved document or agent execution. */
export function useSkillTrial(doc: SkillDocument | undefined, visible: boolean) {
  const actor = useQueryClient().getQueryData<Actor>(['actor']);
  const [entrypoint, setEntry] = useState('');
  const [policyId, setPolicy] = useState('');
  const [target, setTarget] = useState<SkillDocument['pythonTarget']>();
  const [sample, setSample] = useState('{}');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [pending, setPending] = useState<Request>();
  const [receipt, setReceipt] = useState<SkillSandboxReceipt>();
  const active = useRef<AbortController | null>(null);
  const checked = useRef<{document: SkillDocument; check: SkillPreviewValidation} | null>(null);
  const files = doc?.files.filter(file => file.path.endsWith('.py')) ?? [];
  const policies = useQuery({
    queryKey: ['skill-script-policies', actor?.userId, actor?.workspaceId],
    queryFn: ({signal}) => scriptPolicies(signal), enabled: visible && files.length > 0, retry: false,
  });
  const items = !policies.isError && policies.data?.status === 'configured' ? policies.data.items : [];
  const policy = items.find(item => item.id === policyId);
  const document = useMemo(() => doc && policy?.draftExecution === true && doc.files.some(f => f.path === entrypoint && f.path.endsWith('.py'))
    ? {...draftDocument(doc), entrypoint, policyVersionId: policy.id, ...(target && {pythonTarget: target})}
    : undefined, [doc, entrypoint, policy?.id, policy?.draftExecution, target]);

  useEffect(() => () => active.current?.abort(), []);
  useEffect(() => {
    if (!doc?.files.some(f => f.path === entrypoint)) setEntry('');
  }, [doc, entrypoint]);
  useEffect(() => {
    setReceipt(undefined);
    setError('');
  }, [document, sample]);

  async function run() {
    if (active.current || busy || (!pending && (!document || policies.isFetching))) return;
    const controller = new AbortController();
    const {signal} = controller;
    active.current = controller;
    let request = pending;
    setBusy(true);
    setError('');
    setReceipt(undefined);
    try {
      let result: SkillSandboxReceipt;
      if (pending) {
        result = await service.previewResult(pending.key, signal);
      } else if (document) {
        let input: Record<string, unknown>;
        try {
          input = JSON.parse(sample);
          if (!input || Array.isArray(input) || typeof input !== 'object' ||
            new TextEncoder().encode(JSON.stringify(input)).length > 65536) throw new Error();
        } catch { setError('请输入有效的 JSON 对象，上限 64 KiB。'); return; }
        // Only reuse checks for the same document, script, environment and Python version.
        const check = checked.current?.document === document ? checked.current.check : await service.checkPreview(document, signal);
        if (signal.aborted) return;
        if (check.valid !== true || !Array.isArray(check.issues) || check.issues.some(issue => issue.severity === 'error')) {
          setError((Array.isArray(check.issues) && check.issues.find(issue => issue.severity === 'error')?.message) || '文件检查未通过，请核对后再运行。');
          return;
        }
        if (!/^[a-f0-9]{64}$/.test(check.contentDigest) || !/^[a-f0-9]{64}$/.test(check.packageHash))
          throw new Error('文件检查结果不完整。');
        checked.current = {document, check};
        request = {key: clientUuid(), check, document};
        result = await service.previewRun(request.key, {document, input}, signal);
      } else return;
      if (signal.aborted) return;
      if (!request || result.status !== 'succeeded' || result.operationId !== request.key ||
          result.contentDigest !== request.check.contentDigest || result.packageHash !== request.check.packageHash ||
          typeof result.output !== 'string') throw new Error('沙箱回执不匹配。');
      setPending(undefined);
      if (request.document === document) setReceipt(result);
      else setError('原请求已运行成功。文件或试跑设置已经变化，请按当前设置重新试跑。');
    } catch (cause) {
      if (signal.aborted) return;
      const unknown = service.uncertain(cause) || (pending && cause instanceof ApiError && [401,403,404].includes(cause.status));
      setPending(unknown ? request : undefined);
      setError(service.messageFor(cause));
    } finally {
      active.current = null;
      if (!signal.aborted) setBusy(false);
    }
  }
  return {
    files, policies, items, policy, entrypoint, setEntry, setPolicy, target, setTarget, sample, setSample,
    receipt, error, busy, pending, run, canRun: !!document && !policies.isFetching,
  };
}

export type SkillTrial = ReturnType<typeof useSkillTrial>;
