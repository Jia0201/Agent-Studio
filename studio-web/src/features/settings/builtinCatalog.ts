import { settingsApi } from './settingsApi';

export type BuiltinSkill = {
  id: string; name: string; description: string; instructions?: string; files: string[];
  sourceUrl?: string; revision?: string; license?: string;
};
export type BuiltinAgent = {
  id: string; name: string; systemPrompt: string; tools: string[];
  skills?: BuiltinSkill[]; skillStatus?: 'unavailable';
};
export type Activity = {sessionId: string; action: string; status: string; createdAt: string};
export type BuiltinCatalog = {agents: BuiltinAgent[]; activity: Activity[]};

export const actions: Record<string, string> = {
  start: '新建会话', message: '发送消息', approve: '确认修改', reject: '拒绝修改',
  edit: '同步草稿', mode: '调整确认方式', save: '保存 Agent', undo: '撤销修改',
};
export const statuses: Record<string, string> = {succeeded: '成功', failed: '失败', processing: '处理中'};
export const outcomes: Record<string, string> = {applied: '已更新草稿', pending: '修改建议等待确认', answered: '已回复，草稿未修改'};
export const steps: Record<string, string> = {
  accepted: '已受理需求', catalog: '已读取可用资源', runtime: '已核对运行环境', submitted: '已提交运行请求',
  model: '已调用模型', reply: '已收到回复', sandbox_closed: '已关闭运行会话', session_retained: '已保留运行会话', validated: '已校验配置建议',
};

const path = '/agent-builder/builtin';
const isText = (value: unknown) => typeof value === 'string';
const time = (value: unknown) => isText(value) && Number.isFinite(Date.parse(value));

function skillInfo(skill: BuiltinSkill): BuiltinSkill | undefined {
  if (!skill || typeof skill !== 'object') return;
  const {id, name, description, instructions, files, sourceUrl, revision, license} = skill;
  if (![id, name, description].every(text => isText(text) && !!text.trim())
      || !Array.isArray(files) || !files.every(isText) || !files.includes('SKILL.md')
      || new Set(files).size !== files.length
      || [instructions, sourceUrl, revision, license].some(value => value != null && !isText(value))) {
    return;
  }
  return {id, name, description, instructions, files, sourceUrl, revision, license};
}

function agentInfo({id, name, systemPrompt, tools, skills, skillStatus}: BuiltinAgent): BuiltinAgent {
  if (!isText(id) || !id.trim() || !isText(name) || !name.trim()) throw new Error('智能体标识不完整。');
  // 缺少任一挂载时，禁止把剩余提示词或工具当成完整配置展示。
  const unavailable: BuiltinAgent = {id, name, systemPrompt: '', tools: [], skillStatus: 'unavailable'};
  if (skillStatus !== undefined || !isText(systemPrompt) || !systemPrompt.trim()
      || !Array.isArray(tools) || !tools.every(isText) || (skills !== undefined && !Array.isArray(skills))) {
    return unavailable;
  }
  const mounted: BuiltinSkill[] = [];
  for (const raw of skills ?? []) {
    const item = skillInfo(raw);
    if (!item || mounted.some(previous => previous.id === item.id)) return unavailable;
    mounted.push(item);
  }
  return {id, name, systemPrompt, tools, skills: skills === undefined ? undefined : mounted};
}

function activityInfo({sessionId, action, status, createdAt}: Activity) {
  if (!isText(sessionId) || !/^[\w-]{1,128}$/.test(sessionId) || !isText(action) || !Object.hasOwn(actions, action)
      || !isText(status) || !Object.hasOwn(statuses, status) || !time(createdAt)) {
    throw new Error('操作记录不完整。');
  }
  return {sessionId, action, status, createdAt};
}

export async function readBuiltins(signal: AbortSignal): Promise<BuiltinCatalog> {
  const data = await settingsApi<BuiltinCatalog & BuiltinAgent>(path, {signal});
  // 旧版平台只提供首页助手。空间模型和默认策略不属于助手的挂载清单。
  const agents = data.agents === undefined ? [agentInfo({...data, id: 'agent-builder'})] : data.agents.map(agentInfo);
  if (new Set(agents.map(agent => agent.id)).size !== agents.length || data.activity.length > 50) {
    throw new Error('无法确认内置智能体清单。');
  }
  return {agents, activity: data.activity.map(activityInfo)};
}

type Detail = Activity & {finishedAt: string | null; result?: string; steps: {step: string; at: string}[]};

export async function readActivity(item: Activity, signal: AbortSignal): Promise<Detail> {
  const params = new URLSearchParams({action: item.action, createdAt: item.createdAt});
  const data = await settingsApi<Detail>(path + '/activity/' + encodeURIComponent(item.sessionId) + '?' + params, {signal});
  const row = activityInfo(data);
  const hasTurn = row.status === 'succeeded' && ['start', 'message'].includes(row.action);
  if (row.sessionId !== item.sessionId || row.action !== item.action || row.createdAt !== item.createdAt
      || (data.finishedAt !== null && !time(data.finishedAt))
      || (data.result !== undefined && (!hasTurn || !isText(data.result) || !Object.hasOwn(outcomes, data.result)))
      || !Array.isArray(data.steps) || data.steps.length > (hasTurn ? 8 : 0)
      || !data.steps.every(event => isText(event.step) && Object.hasOwn(steps, event.step) && time(event.at))) {
    throw new Error('无法确认运行详情。');
  }
  return {...row, finishedAt: data.finishedAt, result: data.result, steps: data.steps.map(({step, at}) => ({step, at}))};
}
