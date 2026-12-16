# Java 迁移接口差异盘点（2026-11-01）

2026-11-04 的模型媒体、异步任务和大文件迁移收尾见 [最新记录](MODEL-MEDIA-COMPLETE-20261104.md)。下文“仅chat”“没有资产接口”等描述属于历史盘点，不代表当前源码。

后续体验应用、Skills 草稿/文件工作区及 MCP 双来源工作区的实现与验证，以 [2026-11-02 增量报告](EXPERIENCE-WORKSPACE-INCREMENT-20261102.md) 为准。本文保留原盘点时间点和失败证据，不将旧快照中的缺口作为当前源码结论；共享运行实例是否加载需另行核实。

## 范围与证据口径

本次只读对照 `studio-web/src` 的工作台调用、`studio/apps/api` 的旧 Fastify 路由，以及 Java 的 `PlatformServer → AccountApi → 各 API` 接线。没有启动旧平台，没有执行浏览器，没有发送模型请求、MCP 调用或写入共享数据库。这里只证明源码存在及接线，不把构建、健康检查或 GET 200 当成完整业务验收。并行开发中的文件可能在此快照后继续变化，需以最终集成测试重新确认。

旧 Node 明确注册的路由共 **147 个 method/path 组合**，完整列在下文。额外核对了变量 URL、条件分支、图片地址及下载链接：不能只扫描 `api('/固定路径')`。新增 Java 原生 `/v2`、H5 消费及独立 MCP 路由单列；旧内部 Python 执行写接口不是应当机械重建的缺口。

状态含义：**接线**=源码中有处理和 Main 注入；**部分**=有路由但语义受限；**缺口**=无等效处理；**在建**=代码已经出现但尚不能确认本轮集成验收；**替代**=旧内部机制由官方服务/新版流程替代。所有“接线”项仍需独立运行证据，本文不宣称部署成功。

## 当前最重要的差异

|模块|当前源码事实|现有页面影响/剩余工作|
|---|---|---|
|模型媒体与附件|`ModelConversations.submit` 仅允许 chat；非 chat 为 `MODEL_OPERATION_NOT_MIGRATED`，非空附件为 `MODEL_ATTACHMENTS_NOT_MIGRATED`。`assets()` 验证会话后固定返回空数组；尚无 `/api/artifacts` handler。|模型操场工作台保留图像/视频/附件入口。普通聊天通不代表这些功能迁完；需资源存储、媒体适配、任务状态、下载/缩略图/重试完整闭环。|
|模型与 Agent 协议|模型操场代码包含 OpenAI、Responses、Anthropic；`ExecutionResources` 的 Agent 路径当前仅接受 OpenAI 兼容 chat，full-url 也拒绝。|模型可在操场使用不意味着可被 Agent 编译；需要显式能力适配和可理解的错误，不能取消校验掩盖差异。|
|记忆|资源 API 可以保存 memory manifest；`DefinitionCompiler` 对 memoryResourceIds/memoryWrite 返回 `MEMORY_RESOURCE_INTEGRATION_PENDING`。|“记忆条目保存”不等于官方 Agent 实际读取/写入。需适配官方记忆机制和隔离/版本证据。|
|Skills|instruction_only 接入官方 workspace Skill。新 `SkillPackagesApi` 可校验/归档 sandbox 包及读取已批准策略；Main 当前批准列表为空；编译器拒绝 sandbox 执行。|有上传包代码仍不代表安全执行边界完成。需要真实 sandbox 服务、管理员策略配置、执行与事件/产物接口；不能宿主直接执行。|
|MCP|独立 Java MCP 服务有发现、批准、调用与目录漂移检查，编译器通过平台管理桥接注册受限 binding。工作台 RuntimeResources 只保存 MCP manifest，没有目录、连接测试、调用审计操作页面/平台兼容接口。|不能以 SDK/服务测试替代 MCP 管理页完成。需平台鉴权的目录/测试/授权/调用记录合同，不能把 gateway 管理令牌交给浏览器。|
|发布网页与外部流式接口|本轮新 `PublishedChannelsApi`、`ExternalAgentApi` 已出现并挂载 Main/AccountApi/PlatformServer。外部接口由 API Key 鉴权并仅输出公开事件。|这是新增代码，不是已有线上验证；需幂等、重连、撤销、会话范围和错误分支验收。不得把调试原始模型/工具载荷推给消费端。|
|批量测试|本轮新增 `AgentTestingApi` 版本化测试集、派发回执和官方运行观察；接线状况见逐接口表。|`TestWorkspace` 的 5 个旧接口均要覆盖，不能只返回空测试列表。需真实官方测试批次及重复派发/未知结果验证。|
|图标|本轮新增 `AgentIconsApi` 私有 PNG 上传/读取、存储校验，沿用 generic resource，无新增表。|需 Main/AccountApi 挂载且 legacy/canonical 两条保存入口校验上传引用归属；历史版本不得替换图片。|
|观测中心|官方 evidence/read projection 已接；overview recentRuns 有数量/时间预算和缓存，为有界最新会话视图。|不能宣称全量历史搜索或所有统计都迁完；缺失字段必须标未采集，最终版本需实际渲染检查（本轮未做）。|
|知识服务|用户本轮明确暂停知识服务产品/接口；工作台仅保留边界页。|按用户要求暂停，不继续选型或开发接口；不计入本轮应继续实施的缺口。|

## 页面与后端模块对照

|页面/源码调用点|主要接口|覆盖判断|
|---|---|---|
|登录、UserMenu、设置|auth/me/login/logout、me/profile/avatar/password|Java 账户与权限实现存在；头像依赖独立资产配置，缺配置503。验证码 GET 会创建挑战，因此只读回归不调用它。|
|租户与空间|contexts、platform/tenants、tenants members/workspaces/candidates|CRUD/成员管理路由均有；后台角色/空间隔离仍需回归，不等于普通用户都可访问。|
|configuration.tsx 模型管理|catalog preview/import、providers、credentials/test、deployments/check/settings/defaults|主要页面路径已接；旧 catalog-diff/supplement 和 validations 无 Java 等效，目前未找到工作台调用。|
|workbench.tsx/use-runs.ts 模型操场|runs、events SSE、asset-sessions、artifacts|文本单/双模型链路有代码；媒体与附件仍缺；SSE 是模型业务域，不要和官方 Agent Run 混为一个状态机。|
|records.tsx 记录/用量|conversations、experiments、usage/export|文本模型对应记录与 CSV 路由有；不代表旧库历史已迁移、非文本用量已覆盖。|
|AgentStudioRoute/MemberEditor/ResourceBinding|applications、draft、deployments、agent-resources、agent-model-options|编辑保存路径有；编译/真实执行仍受模型/资源适配范围约束。|
|AgentIconPicker/AgentAvatar|POST agent-icons、GET agent-icons/:id|本轮补后端；图片是 `<img src>`，不是 api() 调用，不能漏查。|
|useAgentDebug|compile、agent-runs、application runs、run/events/cancel；发布入口改用 deployment runs|新 Java 关联需要 sessionId；accepted 时 run 可为空，不能臆造 Run ID。Java 路径使用持久事件查询，旧 stream URL不继续轮询404。|
|ReleaseWorkspace|versions/releases、publish、rollback|正式发布版本有源码；旧单独 freeze/release/deployment 创建不是当前用户流程。|
|TestWorkspace|suites GET/POST/PATCH、batches POST/GET|5 条路径必须一起接；轮询限运行中。当前新增实现需最终集成验证。|
|RuntimeResources/SkillPackageManager|agent-resources、sandbox/policies、skill-packages|资源列表不是 MCP 发现、执行日志或 sandbox 执行；包归档和运行能力须分开。|
|TemplatesPage/TemplateUseDialog|design-documents 列表/版本/create/update/use-template|版本化设计文档处理存在；模型/资源引用按作用域过滤；模板使用后仍需有效配置。|
|CardsPage/ExperienceCards|result_card 设计文档、publish、experience/runs/:id/cards|卡片配置发布有实现，基于真实运行卡片提取旧接口仍缺。ExperienceCards 仍由 MobileHomePage 引用；不能仅看新 H5 页面忽略此源码依赖。|
|MobileHomePage|mobile_home 设计文档、initialize、publish|配置、固定发布、会话接口存在。旧 useMobileExperience hook 本次未找到业务组件调用，不能当成当前入口已验收。|
|H5Experience/独立 studio-mobile|bootstrap-tickets、mobile/channel/*|工作台是授权宿主；H5 是独立工程。新票据/消费 API 源码有实现，不可把历史组件模拟截图当 Java 真联调。|
|StudioHome/Gallery/Observation|overview/gallery、application 列表、v2 session evidence|有实现及限定最近数据；完整页面/详情、历史大数据分页要单独验收。|
|Agent API Keys|列表/options/create/revoke、外部 chat_stream|管理端和消费端身份分离，外部消费本轮新加，尚待本轮测试结果。|

## 旧 Node 完整路由清单

下表按实际注册文件逐项列出。`id`、`versionId` 等占位符保留旧合同名称。列中的 Java 类均位于 `studio-platform-java/src/main/java/io/agentstudio/platform/`。


### studio/apps/api/agents/applications.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/agent-applications`|接线|AgentApplicationsApi/PublicationApi：固定配置、官方运行投影，需带sessionId关联|
|POST|`/api/agent-applications`|接线|AgentApplicationsApi/PublicationApi：固定配置、官方运行投影，需带sessionId关联|
|GET|`/api/agent-applications/:id`|接线|AgentApplicationsApi/PublicationApi：固定配置、官方运行投影，需带sessionId关联|
|PATCH|`/api/agent-applications/:id/draft`|接线|AgentApplicationsApi/PublicationApi：固定配置、官方运行投影，需带sessionId关联|

### studio/apps/api/agents/design-documents.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/studio/design-documents`|接线/部分|DesignDocumentsApi + MobileExperienceApi；result_card/mobile_home发布，模板以use-template使用|
|GET|`/api/studio/design-documents/:id/versions`|接线/部分|DesignDocumentsApi + MobileExperienceApi；result_card/mobile_home发布，模板以use-template使用|
|POST|`/api/studio/design-documents`|接线/部分|DesignDocumentsApi + MobileExperienceApi；result_card/mobile_home发布，模板以use-template使用|
|PATCH|`/api/studio/design-documents/:id`|接线/部分|DesignDocumentsApi + MobileExperienceApi；result_card/mobile_home发布，模板以use-template使用|
|POST|`/api/studio/design-documents/:id/publish`|接线/部分|DesignDocumentsApi + MobileExperienceApi；result_card/mobile_home发布，模板以use-template使用|
|POST|`/api/studio/design-documents/:id/use-template`|接线/部分|DesignDocumentsApi + MobileExperienceApi；result_card/mobile_home发布，模板以use-template使用|

### studio/apps/api/agents/executions.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|POST|`/api/agent-applications/:id/compile`|接线|AgentApplicationsApi/PublicationApi：固定配置、官方运行投影，需带sessionId关联|
|POST|`/api/agent-runs`|接线|AgentApplicationsApi/PublicationApi：固定配置、官方运行投影，需带sessionId关联|
|GET|`/api/agent-runs/:id`|接线|AgentApplicationsApi/PublicationApi：固定配置、官方运行投影，需带sessionId关联|
|GET|`/api/agent-applications/:id/runs`|接线|AgentApplicationsApi/PublicationApi：固定配置、官方运行投影，需带sessionId关联|
|POST|`/api/agent-runs/:id/cancel`|接线|AgentApplicationsApi/PublicationApi：固定配置、官方运行投影，需带sessionId关联|
|GET|`/api/agent-runs/:id/events`|接线|AgentApplicationsApi/PublicationApi：固定配置、官方运行投影，需带sessionId关联|
|GET|`/api/agent-runs/:id/stream`|替代|未提供旧 stream；Java UI按 sessionId GET events，v2官方stream另列|
|POST|`/internal/agent-runs/:id/register`|替代|官方 AgentScope Service 持有运行/事件/检查点；平台 ExecutionLinks 只保存链接和派发回执|
|GET|`/internal/agent-runs/:id/snapshot`|替代|官方 AgentScope Service 持有运行/事件/检查点；平台 ExecutionLinks 只保存链接和派发回执|
|POST|`/internal/agent-runs/:id/heartbeat`|替代|官方 AgentScope Service 持有运行/事件/检查点；平台 ExecutionLinks 只保存链接和派发回执|
|POST|`/internal/agent-runs/:id/events`|替代|官方 AgentScope Service 持有运行/事件/检查点；平台 ExecutionLinks 只保存链接和派发回执|
|POST|`/internal/agent-runs/:id/finish`|替代|官方 AgentScope Service 持有运行/事件/检查点；平台 ExecutionLinks 只保存链接和派发回执|
|POST|`/internal/agent-runs/:id/tools/application_context/invoke`|替代|官方 AgentScope Service 持有运行/事件/检查点；平台 ExecutionLinks 只保存链接和派发回执|

### studio/apps/api/agents/external.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/agent-api-keys`|接线|AgentApiKeys：散列存储，限定scope/application；消费接口另列|
|POST|`/api/agent-api-keys`|接线|AgentApiKeys：散列存储，限定scope/application；消费接口另列|
|DELETE|`/api/agent-api-keys/:id`|接线|AgentApiKeys：散列存储，限定scope/application；消费接口另列|
|POST|`/agent/chat_stream/:workspaceId/:applicationId`|接线/在建|ExternalAgentApi + PlatformServer，API Key鉴权、公开SSE；本轮未做消费写请求验收|

### studio/apps/api/agents/icons.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|POST|`/api/agent-icons`|接线|AgentIconsApi：本轮新代码，4个受控H2测试待根统一执行；需要全部配置保存入口校验|
|GET|`/api/agent-icons/:id`|接线|AgentIconsApi：本轮新代码，4个受控H2测试待根统一执行；需要全部配置保存入口校验|

### studio/apps/api/agents/mobile-home.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|POST|`/api/studio/experience/runs/:id/cards`|缺口|设计卡片已接，基于运行结果的 experience/cards 接口未接|
|POST|`/api/studio/mobile-homes/initialize`|接线|MobileExperienceApi：固定presentation/发布/会话，消费新入口由独立H5 channel承接|
|GET|`/api/studio/mobile-homes/:id/published`|接线|MobileExperienceApi：固定presentation/发布/会话，消费新入口由独立H5 channel承接|
|GET|`/api/studio/mobile-homes/:id/sessions`|接线|MobileExperienceApi：固定presentation/发布/会话，消费新入口由独立H5 channel承接|
|GET|`/api/studio/mobile-homes/:id/sessions/:sessionId`|接线|MobileExperienceApi：固定presentation/发布/会话，消费新入口由独立H5 channel承接|
|POST|`/api/studio/mobile-homes/:id/runs`|接线|MobileExperienceApi：固定presentation/发布/会话，消费新入口由独立H5 channel承接|
|POST|`/api/studio/mobile-homes/:id/publish`|接线|MobileExperienceApi：固定presentation/发布/会话，消费新入口由独立H5 channel承接|

### studio/apps/api/agents/releases.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|POST|`/api/agent-applications/:id/publish`|接线|AgentApplicationsApi/PublicationApi：固定配置、官方运行投影，需带sessionId关联|
|POST|`/api/agent-releases`|替代|新发布流程由 applications/:id/publish 原子注册版本/指针；旧高级创建接口未保留|
|GET|`/api/agent-applications/:id/releases`|接线|AgentApplicationsApi/PublicationApi：固定配置、官方运行投影，需带sessionId关联|
|POST|`/api/agent-deployments`|替代|新发布流程由 applications/:id/publish 原子注册版本/指针；旧高级创建接口未保留|
|POST|`/api/agent-deployments/:id/rollback`|接线|PublicationApi：回滚发布指针，不改在途Run|
|POST|`/api/agent-deployments/:id/runs`|接线/在建|PublishedChannelsApi，当前固定发布版本消费；本轮待测试|

### studio/apps/api/agents/resources.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/agent-resources`|部分|Resources list/create，RuntimeResourcesApi版本读写；memory/sandbox未接执行，MCP管理UI不完整|
|POST|`/api/agent-resources`|部分|Resources list/create，RuntimeResourcesApi版本读写；memory/sandbox未接执行，MCP管理UI不完整|
|GET|`/internal/agent-resources/:versionId/content`|替代|官方 AgentScope Service 持有运行/事件/检查点；平台 ExecutionLinks 只保存链接和派发回执|
|POST|`/internal/agent-memory::query`|缺口|官方记忆适配尚未实现；不恢复旧运行域写者|
|POST|`/internal/agent-memory::cas`|缺口|官方记忆适配尚未实现；不恢复旧运行域写者|
|POST|`/internal/agent-runs/:id/mcp/:versionId/list`|替代|官方 Agent → studio-mcp MCP transport；不保留旧 Node run 工具调用入口|
|POST|`/internal/agent-runs/:id/mcp/:versionId/call`|替代|官方 Agent → studio-mcp MCP transport；不保留旧 Node run 工具调用入口|
|GET|`/internal/agent-runs/:id/checkpoints`|替代|官方 AgentScope Service 持有运行/事件/检查点；平台 ExecutionLinks 只保存链接和派发回执|
|POST|`/internal/agent-runs/:id/checkpoints`|替代|官方 AgentScope Service 持有运行/事件/检查点；平台 ExecutionLinks 只保存链接和派发回执|

### studio/apps/api/agents/sandbox.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/agent-sandbox/policies`|部分|SkillPackagesApi：只读已批准策略列表，Main 当前空清单；无运行时验证|
|POST|`/api/agent-sandbox/policies`|缺口|无管理员新增/删除策略 API；当前仅配置注入|
|DELETE|`/api/agent-sandbox/policies/:id`|缺口|无管理员新增/删除策略 API；当前仅配置注入|
|POST|`/api/agent-skill-packages`|接线/部分|SkillPackagesApi：归档与读回校验，不表示 sandbox 可执行|
|GET|`/api/agent-skill-packages/:versionId`|接线/部分|SkillPackagesApi：归档与读回校验，不表示 sandbox 可执行|
|GET|`/api/agent-sandbox/executions/:executionId`|缺口|无 sandbox execution/assets 读取处理|
|GET|`/api/agent-sandbox/assets/:id/content`|缺口|无 sandbox execution/assets 读取处理|
|GET|`/internal/agent-skill-packages/:versionId/content`|缺口/替代|Skill 包内容读取、隔离执行claim/events/artifacts/finish尚无新sandbox闭环；不能恢复旧Python双写|
|POST|`/internal/agent-runs/:id/skills/:versionId/invoke`|缺口/替代|Skill 包内容读取、隔离执行claim/events/artifacts/finish尚无新sandbox闭环；不能恢复旧Python双写|
|POST|`/internal/skill-executions/:executionId/claim`|缺口/替代|Skill 包内容读取、隔离执行claim/events/artifacts/finish尚无新sandbox闭环；不能恢复旧Python双写|
|POST|`/internal/skill-executions/:executionId/events`|缺口/替代|Skill 包内容读取、隔离执行claim/events/artifacts/finish尚无新sandbox闭环；不能恢复旧Python双写|
|POST|`/internal/skill-executions/:executionId/artifacts`|缺口/替代|Skill 包内容读取、隔离执行claim/events/artifacts/finish尚无新sandbox闭环；不能恢复旧Python双写|
|POST|`/internal/skill-executions/:executionId/finish`|缺口/替代|Skill 包内容读取、隔离执行claim/events/artifacts/finish尚无新sandbox闭环；不能恢复旧Python双写|

### studio/apps/api/agents/studio.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/agent-model-options`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|GET|`/api/studio/overview`|接线/部分|StudioDirectoryApi：scope隔离；recentRuns有界快照非全历史|
|GET|`/api/studio/gallery`|接线/部分|StudioDirectoryApi：scope隔离；recentRuns有界快照非全历史|
|GET|`/api/agent-applications/:id/versions`|接线|AgentApplicationsApi/PublicationApi：固定配置、官方运行投影，需带sessionId关联|

### studio/apps/api/agents/testing.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/agent-applications/:id/test-suites`|在建|AgentTestingApi：本轮新实现，根统一挂载/测试；不是空列表替代|
|POST|`/api/agent-test-suites`|在建|AgentTestingApi：本轮新实现，根统一挂载/测试；不是空列表替代|
|PATCH|`/api/agent-test-suites/:id`|在建|AgentTestingApi：本轮新实现，根统一挂载/测试；不是空列表替代|
|POST|`/api/agent-test-batches`|在建|AgentTestingApi：本轮新实现，根统一挂载/测试；不是空列表替代|
|GET|`/api/agent-test-batches/:id`|在建|AgentTestingApi：本轮新实现，根统一挂载/测试；不是空列表替代|

### studio/apps/api/auth.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/auth/captcha`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|POST|`/api/auth/login/password`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|GET|`/api/auth/me`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|POST|`/api/auth/logout`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|POST|`/api/admin/sessions/revoke`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|POST|`/api/admin/members`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|

### studio/apps/api/me.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/me`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|PATCH|`/api/me/profile`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|GET|`/api/me/avatar`|接线/配置依赖|AccountAssets：私有MinIO，配置缺失503|
|POST|`/api/me/avatar`|接线/配置依赖|AccountAssets：私有MinIO，配置缺失503|
|DELETE|`/api/me/avatar`|接线/配置依赖|AccountAssets：私有MinIO，配置缺失503|
|POST|`/api/me/password`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|

### studio/apps/api/parameter-settings.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/deployments/:id/parameter-settings`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|PUT|`/api/deployments/:id/parameter-defaults`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|

### studio/apps/api/prompt-templates.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/prompt-templates`|接线|AccountApi + Resources/PromptListing：CRUD、固定版本、作用域过滤|
|POST|`/api/prompt-templates`|接线|AccountApi + Resources/PromptListing：CRUD、固定版本、作用域过滤|
|GET|`/api/prompt-templates/:id`|接线|AccountApi + Resources/PromptListing：CRUD、固定版本、作用域过滤|
|PATCH|`/api/prompt-templates/:id`|接线|AccountApi + Resources/PromptListing：CRUD、固定版本、作用域过滤|
|DELETE|`/api/prompt-templates/:id`|接线|AccountApi + Resources/PromptListing：CRUD、固定版本、作用域过滤|
|GET|`/api/prompt-templates/:id/versions`|接线|AccountApi + Resources/PromptListing：CRUD、固定版本、作用域过滤|

### studio/apps/api/provider-catalog.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/provider-catalog`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|POST|`/api/provider-catalog/:providerId/preview`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|POST|`/api/provider-catalog/:providerId/import`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|GET|`/api/provider-connections/:id/catalog-diff`|缺口|未发现 Java 路由；当前工作台未找到直接调用，保留旧接口兼容缺口|
|POST|`/api/provider-connections/:id/supplement`|缺口|未发现 Java 路由；当前工作台未找到直接调用，保留旧接口兼容缺口|

### studio/apps/api/server.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/health`|替代/缺口|只有新 /healthz；无等价依赖ready/队列检查；不能把alive当ready|
|GET|`/api/ready`|替代/缺口|只有新 /healthz；无等价依赖ready/队列检查；不能把alive当ready|
|GET|`/api/system/queue`|替代/缺口|只有新 /healthz；无等价依赖ready/队列检查；不能把alive当ready|
|GET|`/api/providers`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|POST|`/api/provider-connections/custom`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|POST|`/api/providers`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|PUT|`/api/providers/:id`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|GET|`/api/credentials`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|POST|`/api/credentials`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|PATCH|`/api/credentials/:id`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|POST|`/api/credentials/:id/test`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|GET|`/api/deployments`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|GET|`/api/deployments/:id/validations`|缺口|未发现 Java 路由；当前工作台未找到直接调用，保留旧接口兼容缺口|
|POST|`/api/deployments/check`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|POST|`/api/deployments`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|PUT|`/api/deployments/:id`|接线|AccountApi + Resources/ProviderCatalog/ModelParameters；可配置不等于全部执行适配|
|POST|`/api/runs`|部分|ModelConversations 仅 chat；attachments/非chat返回501；文本单/双模型按固定资源版本执行|
|GET|`/api/runs/:id`|接线/部分|ModelApi：文本模型域，不包含未迁移媒体/旧历史数据导入|
|POST|`/api/runs/:id/cancel`|接线/部分|ModelApi：文本模型域，不包含未迁移媒体/旧历史数据导入|
|POST|`/api/runs/:id/retry`|接线/部分|ModelApi：文本模型域，不包含未迁移媒体/旧历史数据导入|
|POST|`/api/runs/:id/reconcile`|部分|ModelApi明确返回 MODEL_RECONCILE_NOT_APPLICABLE（文本即时调用，不支持旧媒体异步任务）|
|GET|`/api/runs/:id/events`|接线/部分|ModelApi：文本模型域，不包含未迁移媒体/旧历史数据导入|
|GET|`/api/conversations`|接线/部分|ModelApi：文本模型域，不包含未迁移媒体/旧历史数据导入|
|GET|`/api/conversations/:id`|接线/部分|ModelApi：文本模型域，不包含未迁移媒体/旧历史数据导入|
|GET|`/api/experiments`|接线/部分|ModelApi：文本模型域，不包含未迁移媒体/旧历史数据导入|
|POST|`/api/experiments`|接线/部分|ModelApi：文本模型域，不包含未迁移媒体/旧历史数据导入|
|POST|`/api/asset-sessions`|部分|ModelApi/ModelConversations：会话可建；assets 固定空数组，附件运行拒绝|
|GET|`/api/asset-sessions/:id/assets`|部分|ModelApi/ModelConversations：会话可建；assets 固定空数组，附件运行拒绝|
|POST|`/api/artifacts`|缺口|Model API 无 artifact handler；工作台上传/读取/缩略图/删除/重试受影响|
|GET|`/api/artifacts/:id`|缺口|Model API 无 artifact handler；工作台上传/读取/缩略图/删除/重试受影响|
|DELETE|`/api/artifacts/:id`|缺口|Model API 无 artifact handler；工作台上传/读取/缩略图/删除/重试受影响|
|POST|`/api/artifacts/:id/thumbnail`|缺口|Model API 无 artifact handler；工作台上传/读取/缩略图/删除/重试受影响|
|POST|`/api/artifacts/:id/reconcile`|缺口|Model API 无 artifact handler；工作台上传/读取/缩略图/删除/重试受影响|
|POST|`/api/artifacts/:id/retry`|缺口|Model API 无 artifact handler；工作台上传/读取/缩略图/删除/重试受影响|
|GET|`/api/usage`|接线/部分|ModelApi：文本模型域，不包含未迁移媒体/旧历史数据导入|
|GET|`/api/usage/export`|接线/部分|ModelApi：文本模型域，不包含未迁移媒体/旧历史数据导入|

### studio/apps/api/tenants.ts

|方法|路径|状态|Java/差异|
|---|---|---|---|
|GET|`/api/me/contexts`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|POST|`/api/me/context`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|GET|`/api/platform/tenants`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|POST|`/api/platform/tenants`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|GET|`/api/tenants/:id/members`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|POST|`/api/tenants/:id/members`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|PUT|`/api/tenants/:id/members/:userId`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|GET|`/api/tenants/:id/workspaces`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|POST|`/api/tenants/:id/workspaces`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|GET|`/api/tenants/:id/workspaces/:workspaceId/members`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|GET|`/api/tenants/:id/workspaces/:workspaceId/candidates`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|PATCH|`/api/tenants/:id/workspaces/:workspaceId`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|
|PUT|`/api/tenants/:id/workspaces/:workspaceId/members/:userId`|接线|AccountApi + Accounts/Tenants：Cookie账户、CSRF、租户空间权限|

## 新接口与跨工程边界（不是旧 Node 缺失项）

|接口族|实现/权限|验收重点|
|---|---|---|
|GET /healthz|PlatformServer|只说明进程可响应，不证明数据库/官方服务健康。|
|GET/POST /v2/agents；GET/PUT /v2/agents/:id；GET /v2/agents/:id/revisions/:revision|ConfigurationStore|固定配置、If/expectedRevision及幂等；上传图标也需校验。|
|GET /v2/resources?agentId|ExecutionLinks/DefinitionCompiler|只投影授权资源；不能暴露凭据引用的真实secret。|
|POST /v2/sessions；GET /v2/sessions/:id|ExecutionLinks|平台链接对应官方会话；原Python checkpoint不迁移恢复。|
|POST /v2/sessions/:id/messages；POST /v2/sessions/:id/cancel|ExecutionLinks|幂等派发/未知不重放；取消不是外部副作用撤销。|
|GET /v2/sessions/:id/events、events/stream、evidence|OfficialServiceClient/ExecutionLinks|管理身份限定同scope；真实官方事件、游标及证据脱敏。消费端不得访问原始Debug。|
|GET /api/agent-api-keys/options|AgentApiKeys|只列当前用户可管理应用。|
|GET/PATCH /api/agent-resources/:id；GET versions、versions/:revision|RuntimeResourcesApi|更新仅instruction_only，固定资源版本不改历史引用；MCP更新暂拒绝。|
|GET /api/agent-test-suites/:id、versions|AgentTestingApi（本轮在建）|额外历史读取；实际接线以本轮集成为准。|
|POST /api/mobile/bootstrap-tickets|MobileChannelApi，登录Cookie|已发布presentation，nonce+audience绑定，票据不可进入URL。|
|POST /api/mobile/channel/exchange|一次性ticket/nonce|仅返回短期消费token；token内存保留，父会话撤销后失效。|
|GET /api/mobile/channel/presentation、sessions、sessions/:id、sessions/:id/events|消费bearer|只输出消费安全字段，不含模型/工具raw evidence；每次检查父身份。|
|POST /api/mobile/channel/runs、sessions/:id/cancel|消费bearer+Origin+X-Studio-Request|accepted/run可空；第一轮展示版本冲突409；已有会话固定presentation。|
|GET /internal/agent-models/:fingerprint|InternalModelAccess|官方模型凭据受限解析，不是浏览器可调用接口。|
|POST /internal/v1/bindings（独立 MCP）|平台管理身份|固定scope/connection/revision，经独立gateway允许列表批准。|
|POST /v1/discover；POST /v1/bindings；GET /v1/bindings/:connectionId/:revision（独立 MCP）|管理员|工具目录摘要/hash，目录漂移拒绝；上游readOnlyHint不是授权。|
|POST /v1/bindings/:connectionId/:revision/calls；/mcp/:connectionId/:revision transport|消费者scope|真实SDK调用、操作幂等账本；结果未知不重放。与管理身份严格分开。|

## 剩余实施与验收顺序

1. 合并本轮在建的 Testing、图标、Skill包归档、发布消费接口接线，先跑单元/合同/HTTP隔离测试，再对固定JAR做受控集成。不得同时 Maven 覆盖运行中JAR。
2. 补模型附件/媒体资产域：上传、私有读取、缩略图、删除、失败/未知结果处理、对应模型适配器；不能仅让旧页按钮消失。
3. 补 MCP 平台管理代理合同及工作台调用：发现/测试/明确批准/版本目录/审计；先受控只读工具，不自动探测真实业务服务。
4. 补 sandbox 独立运行与结果/资产接口及官方Skill桥接，补官方记忆适配。旧Python内部Run写者保持停用，不能双写。
5. 补目录同步差异、模型验证历史、健康依赖检查，以及全量历史/分页语义；历史ID/数据迁移另有验证与回退，不清库。
6. Java与TS合同测试覆盖正反例；受控正式链路验证新入口和现有页面。浏览器只允许Codex内置浏览器，此次没有视觉验收，不启动本地Chrome，也没有真实厂商验证。

## 本次操作边界

- 未修改 studio-web 文件；未启动旧平台；未发送真实Agent/模型/MCP任务；未执行数据库迁移。
- 本文是源码盘点，不引用旧测试数量作为本轮测试结果。
- AgentIconsApi 与 AgentIconsApiTest 是本轮新增源码，构建/测试由根代理统一执行；没有新增表、依赖或远程部署。
- 新API上线前旧链路继续保留文件；通过停止新Java服务或撤下新路由停用新链路，不删除旧库/对象/版本；本轮不启动旧服务。


## 盘点快照

生成时间（本机时区）：`2026-11-01T22:34:47.463720+08:00`。以下 SHA256 对应本文读取版本，后续并行编辑不追溯改写此快照。

|源码|SHA256|
|---|---|
|Main.java|`479194c121cf6d2ecc172c6ebe5ce3545a06d2b164a432015c887a516b3b963e`|
|AccountApi.java|`8a6104bd7e0fc9978f1644e0f8d1c54510a9108cbef3d408b585d6166a5bedec`|
|PlatformServer.java|`30ce3e43fdb61c4e7753a5f7078ed041f85ea62845dd99044b8a68436acc6765`|
|ModelApi.java|`b7a5319daacb29d043521cf6493c8b0b0a1113e042405e7e360eaf5f7e7f787e`|
|ModelConversations.java|`137b98d54655885536bdd599dd8916be047198fabd6f21ddab00b92b732d2d7e`|
|DefinitionCompiler.java|`1b9c7e9388b3b9e3e44f3007a82202a2c3c7f0e4a0f302130c1ec791640604fa`|
|AgentApplicationsApi.java|`693314090c13225bd8747fff3723dffc82525609ac74d30ad3d3136654a6150f`|
|PublicationApi.java|`d905dacfb6f47bf23df225eec297ee4d64f9839c7b9885f5de1868e19c1fb82a`|
|AgentTestingApi.java|`d5f6221920ef561e6fdcb588e36ebd3c14252613c9e5df091106d73b85bf15b0`|
|AgentIconsApi.java|`9c1b56b919479ca2e6817803e1ab4996ffb079ac1b1caf7d38985d093f790430`|
|ExternalAgentApi.java|`75c51221e1965d6d96102da30ee5b1f7d948bf297abe30cf07dbc32e660f0b59`|
|SkillPackagesApi.java|`3819a19663a86b73b38c0950d60f80ace59f896164832978f870e74363ff855c`|

## 只读 HTTP 回归结果（2026-11-01 本轮）

- 脚本：`studio-deploy/http-readonly-regression.mjs`，`node --check` 通过。
- 实际命令：`node studio-deploy/http-readonly-regression.mjs`。使用已有测试登录，仅请求本机 Java 18100；未打印 Cookie/凭据/响应正文。
- 首请求 `GET /api/auth/me`：**401 UNAUTHENTICATED，4089 ms**。脚本立即停止，没有自动重新登录、获取验证码或改变空间。
- 结果：**阻塞，不能据此声称其他端点通过**。需提供有效的现有测试登录 state 后重新执行；禁止为跑通读回归自行创建账号或发运行。
- 原始证据：`studio-deploy/evidence/http-readonly-2026-11-01T14-35-57-755Z-5f357e71-2a22-4540-882c-e783c67479f3.json`。这是不可覆盖的独立文件，后续每次运行生成新的时间戳+UUID证据。
- 脚本可复制命令：`node studio-deploy/http-readonly-regression.mjs http://127.0.0.1:18100 /path/to/current-test-login-state.json`。
- 该脚本固定只读 GET 白名单，最多选择各模块一个已有对象读取详情/版本，不运行 browser、captcha、POST、MCP发现或模型调用。正常认证 last_seen/访问日志更新属于服务内部行为，不代表业务写测试。

### 盘点后并行接线增量

根代理在盘点快照后已添加 `Main.agentIcons` 与 `AccountApi.agentIcons` 注入。上文图标“在建”是快照时状态；目前属于源码已接线、等待统一编译/测试/加载新JAR。没有改写原快照 SHA，也没有把旧运行进程视为已具备新接口。


## 本批接线补充

上文为审查时源码快照，保留当时SHA。随后模型PNG/JPEG附件/私有资产、图标、测试集/批次、发布消费和Skill包已接线，123项平台测试通过；对应更新范围、未完成媒体与多Agent边界见`BACKEND-INCREMENT-20261101.md`。不据此把未联调或未实现项标成完成。

后续又接入真实Run结果卡片、MCP管理目录/测试/审计，并修复会话创建前注册失败污染幂等状态的问题。平台全量142项与后续定向6项、MCP12项通过；加载状态和新增限制以`BACKEND-FOLLOWUP-20261101.md`为准。MCP网关与团队DP新包未在共享环境切换，多成员能力开关仍关闭；这两项不得标为完整业务联调成功。
