import type { ReactNode } from 'react';
import { Input, Select } from '@/shared/ui';
import type { Deployment } from '@/shared/api/client';
import { chatModelLabel } from '@/shared/api/modelDefault';
import type { AgentRuntimeCatalog } from '@/shared/api/runtimeApi';
import type { AgentDraftDefinition, AgentDraftMember } from '../types';
import { clearCompaction, type ContextScope } from '../creation/nativeContext';
import { ExecutionModelField } from '../creation/ExecutionModelField';
import { RuntimeEngineSelector } from './RuntimeEngineSelector';

export function MemberFields({
  applicationNameField, definition, member, applicationId, runtimeCatalog, isolation,
  saving, creating, deploymentsLoading, chatModels, change, onChange,
}: {
  applicationNameField?: ReactNode;
  definition: AgentDraftDefinition;
  member: AgentDraftMember;
  applicationId?: string | null;
  runtimeCatalog?: AgentRuntimeCatalog;
  isolation?: ContextScope['isolation'];
  saving: boolean;
  creating?: boolean;
  deploymentsLoading?: boolean;
  chatModels: Deployment[];
  change: (patch: Partial<AgentDraftMember>) => void;
  onChange: (next: AgentDraftDefinition) => void;
}) {
  const entry = member.key === definition.members[0].key;
  const executionSelect = (
    <Select
      aria-label={creating && entry ? 'Agent 模型' : '成员模型配置'}
      disabled={saving}
      value={member.deploymentId ?? ''}
      onValueChange={(value) =>
        change({ deploymentId: value || null })
      }
    >
      <option value="">
        {deploymentsLoading
          ? '正在读取模型…'
          : chatModels.length
            ? isolation === 'execution' ? '使用默认模型' : creating ? '选择模型（可稍后配置）' : '选择对话模型'
            : '暂无可用对话模型'}
      </option>
      {chatModels.map((item) => (
        <option key={item.id} value={item.id}>
          {chatModelLabel(item.name, item.config.model)}
        </option>
      ))}
      {member.deploymentId &&
        !chatModels.some((m) => m.id === member.deploymentId) && (
          <option value={member.deploymentId}>原模型暂不可用</option>
        )}
    </Select>
  );

  return (
    <div className="as-builder-fields">
      {applicationNameField}
      <label className="as-builder-field">
        <span>成员名称</span>
        <Input
          id="member-name"
          required
          value={member.name}
          maxLength={80}
          placeholder="填写成员名称"
          disabled={saving}
          onChange={(event) => change({ name: event.target.value })}
        />
      </label>
      {entry && (
        <RuntimeEngineSelector
          catalog={runtimeCatalog}
          agentId={applicationId}
          editor
          value={definition.runtime ?? 'agentscope'}
          onChange={(runtime) => onChange({
            ...definition, runtime,
            execution:definition.execution && clearCompaction(definition.execution),
          })}
          disabled={saving}
        />
      )}
      <ExecutionModelField>{executionSelect}</ExecutionModelField>
    </div>
  );
}
