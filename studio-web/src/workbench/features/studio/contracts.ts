import { agentHref } from '../../routes';

export type StudioRun = { id:string;applicationId:string;applicationName:string;status:string;createdAt:string;input:string;completedAt?:string|null;sessionId?:string|null;engine?:string;durationMs?:number|null };
export type StudioOverview = {
  applications:{total:number;draft:number;published:number};
  resources:{skill:number;mcp:number;memory:number};
  recentRuns:StudioRun[];recentRunsError?:string|null;recentRunsScope?:{complete:boolean};
  templates:{id:string;name:string;description:string}[];
};
export type StudioActivity = Pick<StudioOverview,'recentRuns'|'recentRunsError'|'recentRunsScope'>;
export type HomeTotals = Pick<StudioOverview,'applications'> & {cards:{total:number;published:number}};
export type GalleryApplication = { id:string;name:string;icon?:import('@agent-studio/contracts/legacy/agent/applications').AgentIcon;goal:string;applicationVersionId:string;releaseId:string;deploymentId:string;memberCount:number };
export type StudioContext = import('@agent-studio/contracts/legacy/tenants').WorkspaceContext;
export type StudioContexts = {platformAdmin:boolean;currentWorkspaceId:string;items:StudioContext[]};
export type StudioMe = {id:string;displayName:string;phone:string;avatar:{id:string;url:string}|null;role:string;workspace:{id:string;name:string}};

export const runStatusLabels:Record<string,string> = {queued:'排队中',dispatching:'调度中',running:'运行中',waiting_input:'等待输入',waiting_tool_confirmation:'等待工具确认',cancel_requested:'停止中',succeeded:'已完成',failed:'失败',cancelled:'已停止',timed_out:'已超时',unknown:'结果未知'};
export function runHref(run:StudioRun,_view='trace') {return '#/observability/debug?'+new URLSearchParams({application:run.applicationId,run:run.id,...(run.sessionId?{session:run.sessionId}:{})});}
