# 2026-12-28 知识库自动查询与工作台动效

关联[决策 0007](../decisions/0007-knowledge-query-context.md)和[知识库合同](../../studio-contracts/docs/knowledge-v1.md)。

## 变更

- 工作台沿用共享的页面、列表、面板和弹窗动效。知识库目录、文档导入、切片、查询、加工任务和召回记录遵循系统减弱动效与站内动效偏好。
- 查询策略提供模型选择、折叠的知识库摘要和独立开关。试算面板仅展示当前查询处理设置。检索测试按库传递上一轮问题，临时阈值仍需明确保存才影响线上配置。
- 平台在创建时写入内部默认策略标记。查询策略合同新增自动模式。详情中仅可管理用户可见可选的 processing.librarySummary。索引增加加密的摘要、来源材料和版本标记。没有数据库结构迁移。知识服务对检索测试和 Agent 使用同一套查询处理。
- 生成失败时保留原始检索。改写和扩写相互独立，编号、否定条件和重复表达经过校验。召回记录保留各阶段输出，不写入摘要或模型提示词。

## 验证

- Java 运行 `./mvnw -o -pl studio-platform-java,studio-knowledge-java,studio-contracts -am -Dtest=KnowledgeContractTest,KnowledgeSummaryTest,KnowledgeProcessingTest,KnowledgePictureTest,KnowledgeRetrievalTest -Dsurefire.failIfNoSpecifiedTests=false test`。32 项通过，包含模拟模型、平台与知识服务的进程内通信、图片与内嵌图、摘要更新及文档过滤。兼容字段补充后单独复跑合同和摘要用例。
- 在 studio-web 运行 `pnpm exec vitest run src/features/knowledge/Knowledge.test.tsx`，56 项通过。补充旧接口兼容用例后按「旧平台、改写、查询、试算、策略、导入」过滤，15 项通过。知识库目录 TypeScript 检查通过。
- 在 studio-web 运行 `pnpm exec playwright test tests/browser/knowledge.spec.ts --grep '自动查询策略|知识库卡片和列表'`，2 项通过。使用隔离浏览器和模拟接口检查目录的 1920、1440、1024、390 像素宽度，检查查询策略的桌面和窄屏布局、模型选择框高度、默认动效与系统减弱动效。
- 未重启运行中的服务，未使用真实模型、真实 ES 或用户文档验证。本次没有评估实际问答集的召回提升。

## 回退

管理员可关闭改写和扩写，继续使用原问题检索。整体回退时先回退工作台，再回退平台和知识服务及同版合同。回退前将新保存的 auto 枚举转换为旧平台识别的策略或清空 queryPolicy，保留开关和原有词表。旧程序忽略加密的派生字段，不需要删除用户原件、切片或重建向量。重新发布时先升级知识服务与平台，再启用自动查询配置。未收到 autoQuerySupported 时前端保留旧策略，避免向旧接口提交新枚举。
