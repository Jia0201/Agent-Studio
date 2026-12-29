# 首页创建助手的任务设计和资源查询

首页通过既有执行网关提交用户原话，使用同一底座会话。助手自行决定如何澄清、读取规范、检索已授权的资源和提出草稿。页面沿用原有表单和执行步骤。平台不增加模型调用或编排工具循环。

## 助手定义

- 首页助手 1.2 挂载[创建工作流](../../studio-platform-java/src/main/resources/builtin-skills/agent-builder/SKILL.md)和[提示词设计](../../studio-platform-java/src/main/resources/builtin-skills/agent-builder/agent-prompt-design/SKILL.md)。定义提供用途和读取方法，正文由助手通过 `load_skill_through_path` 读取。会话中已读且仍适用的规范可以复用。
- 首次形成业务方案时先评估任务依赖、权限和交付方式，独立选择 ReAct 或 Plan、单智能体或主从协作或 AI Teams。新建时把选择写进配置。续聊沿用已核实的信息，局部修改保留其他设置。
- 沿用 Skills、MCP、模型和模板目录，新增 `studio_list_cards` 和 `studio_list_knowledge`。按需查询空间已发布卡片、当前可见知识库。只取当前页的名称、类别和挂载标识，不加载正文。无匹配时提出创建建议，并说明缺口和替代方案。查询失败时保留原绑定。
- [手机银行示例](../../studio-platform-java/src/main/resources/builtin-skills/agent-builder/agent-prompt-design/references/examples.md)覆盖角色、职责、输入、流程、数据、交接、输出和异常。主智能体用 `changes.systemPrompt`，每位协作成员在原有 `role` 内说明任务、输入、核对方法、交付和异常处理，遵循原定 240 字上限。未增加任何成员字段。
- [创建契约](../../studio-contracts/docs/agent-builder.md)新增两个目录工具名及执行步骤样例。执行网关扩展原有目录工具白名单，平台复用身份核对和发布权限。前端只识别和展示真实工具事件。三个底座的执行逻辑、会话协议和数据表均保持原样。

## 执行证据

切换前的本机平台日志和运行事件显示，同一底座会话在 00:58 有 1 次模型请求、0 次工具调用，在 01:02 有 3 次模型请求、2 次工具调用和 2 次工具返回。第二轮页面显示两次加载 Skill。事件数量不能证明加载了不同的 Skill，也不能证明执行了 MCP 查询或绑定了卡片。两轮所在进程均没有打包新的提示词设计 Skill。

## 验证结果

- Java 定向验证通过平台 30 项、执行网关 4 项。契约测试通过 40 项，前端创建会话和 Skill 事件测试通过 93 项，TypeScript 类型检查通过。
- 使用原创建会话对应的账号与空间，以只读连接调用新查询代码。查到 4 张已发布卡片、4 个可见知识库、22 个 Skills 和 10 个 MCP。按“账户”查询返回 1 张已发布卡片。这是目录查询结果，不能据此断定所有资源都适合挂载。
- 原端口更新后，网关 18108 和平台 18100 的健康检查都返回 200，事件端口 18208 正常监听。已核对启动包中的工作流、网关工具名和两份契约。未新发真实模型消息，未做浏览器交互或容器构建。

## 核对与回退

```sh
./mvnw -pl studio-platform-java,studio-agent-java -am -Dtest=BuilderPromptTest,BuilderSkillCatalogTest,BuilderSandboxTest,WorkspaceToolsTest,BuilderRunRecordsTest,BuilderTurnContextTest,A2uiCardsApiTest#publicationIsScopedToMembersAndSubsequentDraftsRemainPrivate -Dsurefire.failIfNoSpecifiedTests=false verify
(cd studio-contracts && node --test test/agent-builder.test.mjs test/skill-builder.test.mjs)
pnpm -C studio-web exec vitest run BuilderApi.test.tsx skillStream.test.tsx
pnpm -C studio-web typecheck
```

上述测试覆盖发布版本选择、知识库改名后的版本绑定、分页、模型提案、工具注册和事件展示。切换时先更新执行网关，再更新平台与前端。旧网关不认识新增的工具名。新建创建会话核对真实目录查询、草稿和执行步骤，历史会话保留原来的注册。回退先恢复平台定义和前端，再回退网关，保留已写入的历史执行记录。无需迁移数据库。
