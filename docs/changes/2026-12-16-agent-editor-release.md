# Agent 编排、版本与发布

## 调整原因

更换模型时，旧模型继承的温度曾被当成用户显式设置提交。模型能力变更后，个人默认值也可能与当前模型或执行服务不兼容。三种情况均有隔离回归用例。历史截图只有错误码，不能据此确定当时是哪一个参数。

## 修改范围

- Java 平台在 `LegacyDefinitions`、`Resources`、`ModelParameters` 中区分继承值与用户显式设置，保留受支持的 0 值。显式不兼容的参数仍会报错。`PlatformServer` 返回错误码、可用的成员下标和受限参数标签，不回传参数内容。
- 工作台在创建、编排及保存时提供可读提示。必填项校验定位成员和输入框，模型参数冲突可从高级设置修正。删除编排中的记忆入口和重复快捷区，旧绑定随原配置保留。简化单成员协作说明，保留团队授权与既有执行策略。
- Skills、MCP 和知识库在授权范围内先搜索再分页，选择状态跨页保留。对齐标题、任务区、执行限制、动态交互卡片和高级设置。
- 「版本与发布」按发布、开放接口、版本记录、版本对比切换。移除本页手机体验和运行记录快捷入口，独立 H5、观测中心和数据保留。
- `ExternalAgentApi` 的同一 POST 地址支持 `stream` 布尔参数，默认 SSE。传 false 时 HTTP 200 表示已取得终态，仍需检查 status，202 表示等待中。流式返回运行进度和完整消息，不承诺逐字输出。附件沿用发布渠道的鉴权和会话文件服务。切换响应格式或续读游标不产生新任务。详见[开放接口调用说明](../../studio-contracts/docs/external-agent-v1.md)。
- 无表结构、持久化格式或依赖变更。无历史版本回填。

## 复核

从仓库根目录执行。浏览器测试使用合成数据，Java HTTP 用例使用隔离数据库、受控执行端与内存对象存储。两者均不依赖真实客户资料。

```sh
(cd studio-contracts && pnpm test)
./mvnw -pl studio-contracts test
./mvnw -pl studio-platform-java -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=AgentParameterSettingsTest,AgentApplicationsApiTest,AgentModelEndpointTest,AgentBuilderTest,DesignDocumentsApiTest,AccountsApiTest,AgentParameterEndpointTest,PublishedChannelsApiTest,ExternalAgentStreamTest test
(cd studio-web && pnpm test && pnpm build --outDir output/runs/member-polish/dist)
(cd studio-web && pnpm exec playwright test member-editor.spec.ts creation-persistence.spec.ts)
python3 studio-deploy/check_source_secrets.py --include-dist
```

本轮使用构建制品在本机独立端口 5596 检查 1920×1080、1440×900 与 390×844 的页面，截图保存在 `studio-web/output/runs/member-polish/`。仓库默认 Playwright 命令使用独立开发服务，端口见工作台测试配置。浏览器凭据、真实对象存储、厂商模型和生产网关不在这次验证范围。

### 本轮验证记录

- Java 平台指定的 9 个测试类共 55 项通过。Java 合同 20 项、Node 合同 282 项通过。文档更新后单独复测开放接口合同 8 项通过。
- Java HTTP 测试验证订单 CSV 上传、执行端读取和授权下载。原键从 JSON 切换到 SSE 只派发一次，换附件复用原键返回 409。也覆盖等待中、未知结果、失败终态过滤与非法输入。
- 前端类型检查和构建通过。边界测试 12 项通过。一次全量 Vitest 中 436/442 通过，6 项失败集中在 SkillBuilderPage，其中 3 项超过 5 秒超时。并行开发期间此文件从 11 项增至 14 项。以 30 秒超时单独复测 SkillBuilderPage、BuilderApi、MemberResourcePicker、ExternalCallExample，75/75 通过。未对同一快照重新完成整套测试。
- Playwright 在构建产物上运行 13 项用例全部通过，包含上面两组用例和 ui-redesign 的预览、编排两项。新建、保存和发布界面使用受控 HTTP 响应。源码、默认构建及隔离构建凭据检查均未发现命中。

## 追加修复 · 弹窗尺寸和发布提示

在 1440×900 下，原来的发布页高约 404 像素，开放接口页高约 806 像素。工作台现在将四个页签放在同一尺寸的弹窗内，桌面上限 1120×720，较小窗口按视口收缩。标题、页签和关闭按钮保持原位，长内容在正文内滚动。

发布时平台会给执行服务的错误码添加前缀，原页面只识别未加前缀的错误，因而把内部编号显示给了用户。Java 平台保留 HTTP 状态、code 和 error 供客户端判断，在 message 中说明原因与处理办法。页面兼容旧版响应，发布失败、回退失败和读取失败分别显示。团队受限时可以保留团队并请管理员配置支持团队的运行环境，也可以自行返回编排，保留一个成员并保存后重新发布。工作台不会自动删除成员、切换运行环境或重发请求。

回归入口为 `ReleaseWorkspace.test.tsx`、`member-editor.spec.ts`、`PublicationErrorMessageTest` 和 `AgentPublicationsTest`。浏览器使用合成应用及受控发布响应，Java 发布测试使用内存库。复现和修复截图位于本机 `studio-web/output/runs/release-check/`。独立回退本次修改时，可恢复前一版工作台和 Java 平台包，无需调整数据库或发布版本。

本次复测通过前端构建、12 项边界检查、476 项前端测试、10 项 Java 发布测试和 11 项 Chromium 测试。四个页签在 1920×1080、1440×900 和 390×844 下切换时，弹窗与导航的位置和尺寸保持一致。桌面和窄屏均验证了受限提示、返回编排和发布请求只发送一次。截图见上述目录下的 `final/`。未向共享环境发布智能体。

## 启用与回退

先更新 Java 平台，再更新工作台。旧调用方省略 stream 和文件字段时仍按原 SSE 协议调用。回退前让使用新协议的调用方去掉 stream 字段并按 SSE 处理，先恢复旧工作台，再恢复对应的旧平台包。不要更换幂等键重发未知结果的请求。无需改动数据库、历史发布指针或 H5 服务。
