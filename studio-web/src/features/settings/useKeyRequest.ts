import { useEffect, useRef, useState } from 'react';
import { ApiError } from '@/shared/api/client';
import { keyStatus, rateError, readCurrentKey, readKeyReceipt, type KeyOperation, type KeyView } from './agentKeys';

export type KeyActions = {
  onClose: () => void;
  onSaved: (key: KeyView, missingSecret?: boolean) => void;
  onCheck: () => Promise<unknown>;
};

const fieldErrors = {
  INVALID_NAME: {field: 'name', message: '请输入 1 到 80 个字符的密钥名称。'},
  INVALID_KEY_EXPIRY: {field: 'days', message: '请选择有效期。'},
  INVALID_KEY_RATE_LIMIT: {field: 'rate', message: rateError},
  APPLICATION_REQUIRED: {field: 'agents', message: '请至少选择一个智能体。'},
  INVALID_APPLICATION_IDS: {field: 'agents', message: '授权范围无效，请重新选择智能体。'},
} as const;

type Issue = {field?: 'name' | 'days' | 'agents' | 'rate'; message: string};
type Recovery = {kind: 'pending'; requestKey: string} | {kind: 'conflict' | 'inactive'};

export function useKeyRequest({onCheck, onSaved, item}: KeyActions & {item?: KeyView}, operation: KeyOperation | 'revoke' | 'delete', id?: string, onDeleted?: () => void) {
  const lock = useRef(false);
  const mounted = useRef(true);
  const checking = useRef<AbortController | null>(null);
  const [busy, setBusy] = useState(false);
  const [issue, setIssue] = useState<Issue>();
  const [recovery, setRecovery] = useState<Recovery>();
  const [current, setCurrent] = useState<KeyView>();

  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; checking.current?.abort(); };
  }, []);

  function inactive() {
    setRecovery({kind: 'inactive'});
    setIssue({message: '密钥已过期、已撤销或不可用，请关闭后选择有效密钥。'});
    void onCheck();
  }

  async function run<T>(request: (requestKey: string) => Promise<T>, success: (value: T) => void) {
    if (lock.current || recovery) return;
    lock.current = true;
    setBusy(true);
    setIssue(undefined);
    const requestKey = crypto.randomUUID();
    try {
      const result = await request(requestKey);
      if (mounted.current) success(result);
    } catch (cause) {
      if (!mounted.current) return;
      if (!(cause instanceof ApiError) || cause.status >= 500 || cause.status === 408) {
        setRecovery({kind: 'pending', requestKey});
        setIssue({message: '未能确认操作结果，请先核对原请求。'});
      } else if (cause.status === 403) {
        setIssue({message: '当前账号没有此操作权限。'});
      } else if (cause.code === 'API_KEY_SCOPE_LOCKED') {
        setIssue({message: '已撤销密钥的授权范围不能修改，请重新打开记录。'});
        void onCheck();
      } else if (cause.code === 'KEY_REVISION_CONFLICT') {
        setRecovery({kind: 'conflict'});
        setIssue({message: '密钥已更新，请刷新列表后核对最新设置。当前输入会保留。'});
      } else if (operation === 'delete' && cause.code === 'RESOURCE_NOT_FOUND') {
        setIssue({message: '未找到该记录，请核对最新列表。'});
        void onCheck();
      } else if (cause.code === 'API_KEY_INACTIVE' || cause.code === 'RESOURCE_NOT_FOUND') {
        inactive();
      } else if (cause.code === 'IDEMPOTENCY_CONFLICT' || cause.code === 'IDEMPOTENCY_KEY_REQUIRED') {
        setIssue({message: '请求标识冲突或无效，请刷新列表并核对密钥。'});
      } else if (cause.code === 'AGENT_NOT_FOUND') {
        setIssue({field: 'agents', message: '请移除已失效的智能体，核对后重新选择。'});
        void onCheck();
      } else if (cause.code && Object.hasOwn(fieldErrors, cause.code)) {
        setIssue(fieldErrors[cause.code as keyof typeof fieldErrors]);
      } else {
        setIssue({message: '操作未完成，请核对密钥和授权范围。'});
      }
    } finally {
      lock.current = false;
      if (mounted.current) setBusy(false);
    }
  }

  // 结果未知时只读取原操作回执。版本冲突时核对当前值，仍需用户再次提交。
  async function check() {
    if (!recovery || recovery.kind === 'inactive' || lock.current) return;
    const controller = new AbortController();
    checking.current = controller;
    lock.current = true;
    setBusy(true);
    try {
      if (recovery.kind === 'pending' && operation !== 'revoke' && operation !== 'delete') {
        const receipt = await readKeyReceipt(operation, recovery.requestKey, controller.signal, id);
        if (operation === 'update' && receipt.revokedAt !== item?.revokedAt) throw new Error('撤销状态不一致。');
        if (mounted.current) onSaved(receipt, operation === 'create');
        return;
      }
      const latest = await readCurrentKey(id!, controller.signal);
      if (!mounted.current) return;
      if (operation === 'delete') {
        setIssue({message: '仍能查询到此密钥，请稍后再次核对或取消后重试。'});
      } else if (operation === 'revoke') {
        if (latest.revokedAt) onSaved(latest);
        else setIssue({message: '尚未确认撤销结果，请稍后再次核对。'});
      } else if (operation === 'update' ? latest.revokedAt !== item?.revokedAt : keyStatus(latest, Date.now()) !== '有效') {
        inactive();
      } else {
        setCurrent(latest);
        setIssue(undefined);
        setRecovery(undefined);
        void onCheck();
      }
    } catch (cause) {
      if (!mounted.current) return;
      if (cause instanceof ApiError && cause.code === 'RESOURCE_NOT_FOUND') {
        if (operation === 'delete') onDeleted?.();
        else inactive();
      }
      else setIssue({message: cause instanceof ApiError && cause.code === 'KEY_REQUEST_NOT_FOUND'
        ? '尚未查到原请求的回执，请稍后再次核对。' : '暂时无法核对结果，请稍后再次核对。'});
    } finally {
      lock.current = false;
      if (mounted.current) setBusy(false);
    }
  }

  function clearIssue(field: Issue['field']) {
    if (field === issue?.field) setIssue(undefined);
  }
  return {run, busy, issue, clearIssue, recovery, current, check};
}
