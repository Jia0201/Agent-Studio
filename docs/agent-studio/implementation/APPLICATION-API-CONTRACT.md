# 应用与草稿首批 API 合同

2026-09-22，由 WP-00 与 WP-03 对齐。版本：`agent-contract/0.1.0`。机器定义由 WP-03 唯一维护 `packages/contracts/agent/applications.ts`。本文件冻结字段，不表示接口已部署；实际状态见 G0 与交付报告。

## 身份与返回规则

- 沿用登录会话解析 `workspaceId` 和 `ownerUserId`。列表、详情、修改都按两者过滤；跨所有者/空间统一 404。
- 不接受用户传入可写 owner、workspace、hash、版本号、发布时间或运行状态。
- 时间为 UTC ISO 8601；ID 为 UUID。响应含 `requestId`。
- `source` 采用数据库值 `native | imported | external`，界面仅翻译为“平台 / 导入 / 外部”，不另存一套 source 枚举。
- 应用草稿状态不代表运行或部署状态；尚无发布记录时 `latestVersion=null`，不能显示“部署成功”。

## 请求与响应

| 方法 | 路径 | 请求 | 返回 |
|---|---|---|---|
| GET | `/api/agent-applications` | `search?`、`source?`、`cursor?`、`limit?` | `{items: ApplicationSummary[],nextCursor: string|null,requestId}` |
| POST | `/api/agent-applications` | `Idempotency-Key`；`{name,goal,kind,templateKey}` | 201：`{application,draft,requestId}` |
| GET | `/api/agent-applications/:id` | 无 | `{application,draft,requestId}` |
| PATCH | `/api/agent-applications/:id/draft` | `If-Match` 当前 revision；`{definition}` | `{application,draft,requestId}` |

`name` 去除首尾空白后 1–60 字符；`goal` 1–500 字符。`kind=single | multi`，`templateKey=single | sequential | parallel | supervisor`。单 Agent 必须搭配 single；多 Agent 必须搭配后三者之一。外部接入走 WP-10 向导，不通过该 POST 假装完成外部连接。

列表查询保持稳定游标，排序至少包含 `updatedAt` 和 `id`。默认返回未归档应用；分页上限由机器 schema 校验。列表不附加全部草稿正文或私密资源。

已生成 schema：列表默认 30 条、最多 100 条；成员 1–32 个；每成员资源集合最多 32 个且不能重复；成员提示词最多 50,000 字符。当前 MCP 连接表尚未落地，非空 `mcpConnectionIds` 必须明确返回 `409 RESOURCE_BINDING_UNAVAILABLE`，不能保存未授权孤儿 ID；Skill 版本和模型引用均验证现有所有权。

```ts
type ApplicationSummary = {
  id: string;
  name: string;
  goal: string;
  source: 'native' | 'imported' | 'external';
  kind: 'single' | 'multi';
  templateKey: 'single' | 'sequential' | 'parallel' | 'supervisor';
  memberCount: number;
  currentDraftRevision: number;
  latestVersion: number | null;
  createdAt: string;
  updatedAt: string;
  status: 'draft' | 'archived';
};

type DraftDefinition = {
  kind: 'single' | 'multi';
  templateKey: 'single' | 'sequential' | 'parallel' | 'supervisor';
  members: Array<{
    key: string;
    name: string;
    role: string;
    systemPrompt: string;
    deploymentId: string | null;
    skillVersionIds: string[];
    mcpConnectionIds: string[];
  }>;
};

type Draft = {
  applicationId: string;
  revision: number;
  schemaVersion: 'agent-contract/0.1.0';
  definition: DraftDefinition;
  definitionHash: string;
  updatedAt: string;
};
```

## 创建、编辑与未来编译边界

- 创建只在一个事务中写 application、draft 和持久幂等记录，不请求模型、不生成 release，不创建运行事件。
- 同 workspace/owner/幂等键和相同请求摘要返回原应用；相同键不同摘要返回 `409 IDEMPOTENCY_CONFLICT`。内存 Map 不能充当持久幂等实现。
- 幂等重放返回原应用及其**当前**草稿；若期间已保存，revision 可以大于 1，不得为了复现创建响应覆盖后续编辑。
- 当前列表游标按 `updatedAt DESC, id ASC`（毫秒）排序并绑定筛选条件与 owner；条件或身份变化拒绝旧游标。实时分页不承诺并发编辑时的列表快照。
- PATCH 先锁定草稿并检查 revision；不匹配返回 `409 REVISION_CONFLICT` 和当前 revision，不覆盖新版本。
- `definitionHash` 由服务端对规范化定义计算；成员 key 唯一，非法引用在服务端拒绝。允许无模型的未完成草稿，但不能把它标为可运行。
- 初始模板生成的是可编辑成员关系，不产生示例应用、示例运行或预填成功指标。
- 此切片的 `deploymentId` 是主模型草稿选择，Skills/MCP 是待编译资源引用；完整多角色模型、固定 MCP 工具 schema 版本、编排边、预算、context/memory policy 后续在 schema 升级中补全。不得根据此简化字段宣称 WP-03/04 全部完成。
- Compile 必须校验当前资源授权、能力、执行器、模板及预算，并生成 C1 不可变版本和关系投影；已有草稿接口不替代 compile。

## 错误与前端状态

未登录 401；无权或不存在 404；字段无效 400/422；幂等或草稿冲突 409；数据库不可用返回真实 503/服务错误，不改用本地列表。字段错误带具体字段路径且不含密钥。前端加载失败保留筛选并提供重试；提交失败保留输入。

创建成功后刷新当前用户应用列表，并以返回 id 打开应用工作台。离开未保存表单需确认；不把页面默认空列表当作接口请求成功。

## 必需验证

同账号双击与并发提交；同键异摘要；跨账号/空间查询及 PATCH；CAS 冲突；重新加载应用与草稿；模板成员数与字段；无模型调用；持久数据库不可用不伪造成功。真实数据库集成结果和依赖注入契约测试分别报告。
