# 20260927 新版实施记录

日期：2026-09-27。状态：**PARTIAL，尚未达到全量交付或可发布标准**。

本记录是这一批的实际结果，不复用旧报告的 PASS 结论。保留开始时的未提交代码；未重置工作树、未提交／推送 Git、未部署公网、未发起 Live 厂商收费请求。当前 Git 基线为 `ee23538`，工作树还包含此前多批增量。

## 基准与范围账本

- 新版物料已冻结为 `docs/agent-studio/handoff-20260927`，保留来源清单和许可，不把原型 HTML 嵌入应用。
- 原型 SHA-256：`f9918224d32b3afda0c3916136188e7eaa22e704abbae626bba2017290269749`。
- `scripts/agent-coverage-report.ts` 生成 [全量覆盖账本](coverage-20260927/REPORT.md) 及 [机器可读映射](coverage-20260927/coverage.json)：28 页、147 项功能、264 项动作、62 条验收全部列入，包含前端、API、数据表、测试文件及明确缺口。
- 映射到路由、存在测试文件、受控页面成功都不自动标记生产验收 PASS。

## 本批代码落地

| 领域 | 主要文件 | 已实现行为 |
|---|---|---|
| 新版布局 | `apps/web/src/{main,AgentSidebar,routes,styles}`、`features/studio/{StudioHeader,studio.css,useNavigationGuard}` | 新版侧栏、顶栏、导航及手机抽屉；旧深链接兼容；未保存确认；空间切换清理私有页面状态，不取消后台运行 |
| 首页与广场 | `features/studio/{StudioHome,StudioDirectory,TemplatesPage}`、`apps/api/agents/studio.ts` | 当前账户应用／资源／近期运行；手工建立真实草稿；固定发布应用入口；私有模板副本解除私人绑定 |
| 成员配置 | `features/agents/{MemberConfiguration,MemberParameters,OrchestrationWorkspace}`、`packages/domain/agent-model-support.ts` | 每成员独立模型与参数、资源、允许委派目标、上下文及执行限制；不支持的 Agent 适配不可选；模型实验能力不等同于 AgentScope 能力 |
| 编译与执行 | `packages/contracts/agent/{applications,executions}`、`packages/domain/agent-execution-repository.ts`、`apps/worker/agent-engine.ts`、`apps/agent-runtime` | 不可变编译快照、真实 AgentScope 对象及入口、正式 Toolkit 委派；参数省略与 0 保留；限制、工具授权、epoch、真实事件及部分结果 |
| React 调试 | `features/agents/{useAgentDebug,ConversationWorkspace,ExecutionEvidence}` | 读取保存的 Run／事件；按成员累加实际流式文本；最终结果替换局部文本；SSE 断开重读状态而非取消；不拼假请求 |
| 测试与发布 | `packages/domain/{agent-testing,agent-release-repository}`、`apps/api/agents/testing.ts`、`features/agents/{TestWorkspace,ReleaseWorkspace}` | 测试集版本与批次意图；真实候选／基线 Run 和实际结果断言；固定发布与回滚；旧会话固定首次应用版本 |
| 卡片／首页／模板 | `packages/contracts/agent/{design-documents,mobile-home}`、`packages/domain/{agent-design-documents,agent-mobile-home}`、`apps/api/agents/{design-documents,mobile-home}`、`features/studio/{CardsPage,MobileHomePage,useMobileExperience,TemplatesPage}` | 私有草稿、CAS、不可变版本、发布指针；安全字段映射；P17 通过同一真实发布 Run 读取事件；旧会话固定首页和卡片版本 |
| Skill 文本包 | `features/studio/{SkillPackageManager,skillPackage,skills.css}`、`apps/api/agents/sandbox.ts`、`packages/domain/{agent-sandbox,agent-sandbox-repository}` | JSON 完整文本包导入、文件树及 Python 编辑、摘要复核、批准策略选择、MinIO ready 后可见、私有读取／导出／另存 |
| 沙箱执行 | `apps/skill-sandbox`、`packages/database/agent-sandbox-schema.ts` | 独立 broker、gVisor 强制选择、默认断网、固定批准镜像、资源上限、批准只读出口、操作账本／产物关联；不可用不降级宿主执行 |
| 租户与权限 | `packages/contracts/tenants.ts`、`packages/domain/{tenants,tenant-repository,tenant-migration,tenant-model-execution}`、`apps/api/{auth,tenants}`、`apps/worker/engine.ts`、`features/studio/TenantWorkspace.tsx` | 平台权限与空间管理员分离；租户／成员／空间管理；会话轮换；个人所有权不共享；后台与资产边界再次核权 |
| 验收保护 | `packages/domain/test-environment.ts`、`scripts/cli.ts`、相关测试 | 连接前阻止默认外部测试目标；远程自动验收必须显式配置、确认库名并加密，不继承明文豁免 |
| 备份保护 | `scripts/{ops,backup-coverage}.ts`、`tests/unit/backup-coverage.test.ts` | 当前 schema 超出旧备份范围则在连接前拒绝；不把只备份旧表冒充全部数据可恢复 |

以上路径均以仓库根目录为起点；完整具体清单也见 Runtime、租户、移动首页专项记录。不是将当前整个未提交工作树都记成本批新文件。

## 数据库与迁移

本批新增结构：

- `0016_tenant_foundation`：`tenants`、`tenant_memberships`、`platform_role_grants`、`tenant_provisioning_keys`、`tenant_audit_events`；旧 `workspaces` 增加可空 `tenant_id`。
- `0017_agent_sandbox`：`agent_sandbox_events`、`agent_sandbox_executions`、`agent_sandbox_objects`、`agent_sandbox_policies`、`agent_skill_packages`。
- 卡片、测试集、首页、模板和会话版本绑定复用现有资源／版本表，不为每个页面新建重复表。
- `0014`、`0015` 与原 Agent 表属于此前已有增量，本批继续复用，不重建数据库。
- 旧空间归属必须通过 `scripts/tenant-admin.ts` 的显式预览、指纹确认和 CAS；不把原空间管理员自动升级为平台／租户管理员，不复制旧密钥。

**本批发生了外部测试环境误用，不能声称迁移只离线生成。** 总集成首次全栈测试使用已有外部 `.env.test` 并执行了迁移／种子路径，发现后立即停止。只读核验现有迁移日志至 `0017`；缺少事前快照，无法精确断言本批新增的行／表。没有自动删除或回退。详见 [测试环境事件与隔离保护](TEST-ISOLATION-20260927.md)。

部署前仍须验证全库一致性备份、全部 MinIO 私有对象及加密密钥恢复。旧有限表备份不构成新架构可恢复证据；新增迁移未通过隔离环境全量验收。

## AT-01～AT-08 证据分层

| 验收 | 本批已有实现与局部证据 | 本批整体验收状态 |
|---|---|---|
| AT-01 正式框架入口 | Python HTTP 服务构造并运行锁定的 AgentScope，factory 失败会失败；TS 快照／队列／授权接线 | BLOCKED：真实隔离 MySQL／BullMQ 全链路未通过，不能以 Python 测试替代 |
| AT-02 工具往返 | AgentScope Toolkit → 沙箱 HTTP／只读 MCP → 第二轮模型；受控模型请求断言包含结果 | PARTIAL：HTTP 及框架局部通过，真实持久层／runsc 未验证 |
| AT-03 配置生效 | 成员级系统提示词／参数／资源冻结；0、false、省略保持；编辑保存及刷新浏览器断言 | PARTIAL：页面 fixture 与序列化通过；页面→真实库→实际上游新 Run 仍待验证 |
| AT-04 多 Agent | 单 Agent、顺序、并行汇总、主管按实际工具调用委派；allowTargets 与子成员失败策略 | PARTIAL：正式框架＋受控模型通过，真实数据库任务传递待验证 |
| AT-05 Skills／MCP | 指令型 Skill 与沙箱型包分开；私有包授权；只读 MCP；事件与工具调用关联 | PARTIAL：文本包 UI／合同通过；Linux runsc、完整 MCP 管理和写工具未完成 |
| AT-06 上下文记忆 | 框架上下文策略、压缩调用 usage、记忆读／注入／CAS、框架小检查点 | PARTIAL：受控框架通过；新数据库跨进程恢复、大检查点 MinIO 未验收 |
| AT-07 事件恢复 | 持久事件、去重／序号、epoch 围栏、SSE 重读、取消／超时／未知结果分开 | PARTIAL：局部合同通过；实际崩溃／网络分区故障矩阵待隔离环境 |
| AT-08 发布部署 | 固定版本发布／回滚接口、Compose 和部署说明、原模型业务回归用例 | BLOCKED：未实际 Docker 启动／发布调用／回滚验收，未部署公网 |

这些状态不继承旧 `AGENTSCOPE-CORE-REPORT.md` 的历史通过结果；本批修改后的整条链必须重新验证。

## 实际命令与结果

以下为本批收尾实际结果，独立结果文件保留在 `output`（不提交运行秘密）：

| 命令 | 本批结果 | 证据边界 |
|---|---|---|
| `pnpm lint` | PASS | 静态检查 |
| `pnpm typecheck` | PASS | TS 类型检查 |
| `TEST_REPORT_FILE=output/vitest/implementation-unit.json pnpm test:unit` | 264 PASS（30 文件） | 本地单元／SSR；不连接业务数据库 |
| `TEST_REPORT_FILE=output/vitest/implementation-contract.json pnpm test:contract` | 88 PASS | 本地 HTTP 和受控仓库／模型合同；不是 Live |
| `pnpm exec playwright test --config tests/ui/studio.playwright.config.ts` | 14 PASS（最终复跑 58.6 秒） | Vite＋API fixture，真实 React 浏览器；不是全栈 E2E |
| `pnpm test:integration` | 首次执行中断且有失败；加保护后 BLOCKED | 没有本批完整通过报告，不能标绿 |
| `pnpm test:e2e` | 首次 1 失败／1 中断／32 未运行；加保护后 BLOCKED | 原侧栏断言已更新；仍需全栈重跑 |
| `pnpm build` | PASS | React＋API／Worker 构建成功，不等于部署成功 |
| `cd apps/agent-runtime && .venv/bin/python -m pytest -q` | 39 PASS | 正式框架＋受控模型／控制面，不是数据库全链路 |
| `PYTHONPATH=apps/skill-sandbox apps/agent-runtime/.venv/bin/python -m pytest -q apps/skill-sandbox/tests` | 35 PASS | 引擎合同／拒绝规则，不是真实 Linux 隔离验证 |
| Linux runsc／Docker／Live 厂商 | BLOCKED／NOT RUN | Docker 系统授权未完成；没有本轮 Live 费用授权 |

浏览器截图：`output/playwright/studio-ui-20260927/screenshots/`，含首页四宽、广场、成员、测试、发布、租户、设置、卡片、模板、Skill 包及手机首页／体验。它们是受控接口页面证据，不以截图推断后台完成。

独立结果：`output/vitest/implementation-{unit,contract}.json`、`output/playwright/studio-ui-20260927/results.json`、`output/agent-core/20260927-{runtime,sandbox}.xml`。Python 测试保留 Starlette／AnyIO 弃用警告，没有通过屏蔽测试处理。安全收尾修复了冻结租户跨归属读取、严格 Bearer、`no-store`、gVisor 镜像卷／宿主网络和网关原始字节限额；真实 Linux 隔离仍未验证。

Playwright 原始完整结果因旧 reporter 相对路径位于 `tests/ui/output/playwright/studio-ui-20260927/results.json`；已修正未来输出路径，并将原件逐字节复制到上述统一位置，SHA-256 为 `92ae583574b3ffd535130390b14cf82085be6e0452e010cd85a1c17f84f0d923`。`list-only.json` 仅是配置枚举检查，不是执行结果；没有用枚举中的 skipped 状态取代实际 14 项执行。

## 尚未完成，继续保留在范围内

1. 首页自然语言自动生成／修订配置与附件理解；当前完成的是手工创建并保存真实草稿。
2. P21 外部 Agent 流式／异步接入、P22 知识服务检索：未实现，不返回模拟结果。
3. MCP 管理完整工具发现／健康／授权测试与 SSE 型协议、写操作审批。
4. Skill 原资源 CAS 包版本编辑、ZIP／二进制包，Linux gVisor 真实隔离／联网绕行／资源额度验收。
5. 跨账户公共模板／应用分享授权；当前仅私有模板和私有发布应用。
6. 完整观测中心、全库分页筛选／导出、记忆独立修订管理、大于 256 KiB 的检查点私有归档。
7. 测试批次历史和崩溃后自动续建；当前可用原幂等键核对恢复。
8. 手机聊天内嵌卡片、H5 独立发布、头像／语音／附件与完整首页模板库。
9. 平台级真实系统策略设置；当前不能把个人外观偏好当系统策略。
10. 完整 MySQL／Redis／MinIO 集成、旧模型业务 E2E、Live、Docker 启动与回滚；本批安全测试发现的问题及修改也必须在隔离环境重验。

## 启动与回滚交接

- 当前交付不能直接视为服务器发布包。先按 [测试隔离说明](TEST-ISOLATION-20260927.md) 准备隔离库、全量备份和迁移验证，再启动 API／Worker／Python Runtime。
- 现有 `AI_STUDIO_ENV_FILE` 路径用于选择明确的开发／服务器测试配置；秘密只在私密文件／服务环境注入，不通过修改源码配置。
- Python Runtime 使用锁定的 `uv.lock` 和 `agentscope[service]==2.0.8`；按 `deploy/agent-studio/RUNBOOK.md` 注入内部身份及实际镜像 digest，不自动安装独立 agentscope-runtime。
- 脚本沙箱另见 `deploy/agent-studio/SANDBOX-RUNBOOK.md`；没有批准镜像、策略或 runsc 服务时明确不可执行。
- 应用回滚采用既有不可变版本发布指针；数据结构回退不删除表／历史。旧空间租户归属没有自动反向迁移，必须管理员审核与恢复演练。

本批遵循前端设计、浏览器测试和安全开发技能：新版外观实现为 React、显式区分测试替身、默认拒绝越权和无沙箱降级；没有将技能建议当成已经部署的证据。
