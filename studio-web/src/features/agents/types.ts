import type { ReactNode } from 'react';

export type AgentView =
  | 'applications'
  | 'create'
  | 'external'
  | 'preview'
  | 'orchestration'
  | 'member'
  | 'conversation'
  | 'mobile-preview'
  | 'trace'
  | 'context'
  | 'memory'
  | 'skills'
  | 'mcp'
  | 'tests'
  | 'releases'
  | 'settings';

export type DataState = 'idle' | 'loading' | 'ready' | 'empty' | 'error' | 'conflict' | 'stale' | 'unavailable';

export type RunStatus =
  | 'queued'
  | 'dispatching'
  | 'running'
  | 'waiting_input'
  | 'waiting_tool_confirmation'
  | 'cancel_requested'
  | 'succeeded'
  | 'failed'
  | 'cancelled'
  | 'timed_out'
  | 'unknown';

export type Completeness = 'complete' | 'partial' | 'redacted' | 'not_captured';

export type { AgentApplicationSummary, AgentDraftDefinition } from '@agent-studio/contracts/legacy/agent/applications';
export type AgentDraftMember = import('@agent-studio/contracts/legacy/agent/applications').AgentDraftDefinition['members'][number];
export type AgentDraftView = import('@agent-studio/contracts/legacy/agent/applications').AgentApplicationDetail['draft'];

export type AgentMemberSummary = {
  icon?: import('@agent-studio/contracts/legacy/agent/applications').AgentIcon;
  key: string;
  name: string;
  role: string;
  modelLabel?: string | null;
  skillCount: number;
  mcpCount: number;
  toolCount?: number;
  validation?: 'valid' | 'invalid' | 'unknown';
  allowTargets?: string[];
};

export type AgentMessageView = {
  citations?: import('@/features/knowledge/api').Citation[];
  files?: import('@agent-studio/contracts/legacy/agent/sandbox').SessionFile[];
  deliveryState?: import('@/shared/ui/SubmissionFeedback').SubmissionPhase;
  deliveryMessage?: string;
  icon?: import('@agent-studio/contracts/legacy/agent/applications').AgentIcon;
  id: string;
  sequence: string;
  role: 'user' | 'assistant' | 'system' | 'tool';
  content: string;
  memberLabel?: string;
  runId?: string | null;
  createdAt: string;
};

export type AgentRunView = import('@agent-studio/contracts/legacy/agent/executions').AgentRunView & {
  sourceDraftRevision?: number | null;
  lastEventSequence?: string | null;
  error?: { stage: string; code: string; safeMessage: string; retryable: boolean } | null;
};

export type AgentTraceItem = {
  id: string;
  eventSequence: string;
  eventType: string;
  label: string;
  sourceId: string;
  instanceId?: string | null;
  parentSpanId?: string | null;
  completeness: Completeness;
  occurredAt: string;
  status?: 'pending' | 'running' | 'succeeded' | 'failed' | 'unknown';
};

export type AgentResourceItem = {
  id: string;
  name: string;
  kind: 'context' | 'memory' | 'skill' | 'mcp';
  version?: string | null;
  status: 'ready' | 'disabled' | 'invalid' | 'unknown';
  detail?: string | null;
};

export type AgentTestSummary = {
  id: string;
  name: string;
  candidateVersion: string;
  baselineVersion?: string | null;
  status: 'not_run' | 'running' | 'passed' | 'failed' | 'blocked';
  updatedAt: string;
};

export type AgentReleaseSummary = {
  id: string;
  version: string;
  applicationVersionId: string;
  status: 'draft' | 'published' | 'deploying' | 'available' | 'failed' | 'stopped';
  createdAt: string;
};

export type FeatureAction = {
  label: string;
  onClick: () => void;
  kind?: 'primary' | 'secondary' | 'danger';
  disabled?: boolean;
  icon?: ReactNode;
};
