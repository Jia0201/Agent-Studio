# Skills 智能创建

后续的实时执行、保存前调试和版本评测见[12 月 16 日更新](2026-12-16-skill-builder-live.md)。下文记录首版流程。

原来列表只支持手动新建和导入。现在点击刷新左侧的「智能创建」进入 `/skills/builder`，侧栏保持选中 Skills。新建和优化共用一个页面。用户决定何时保存草稿、何时发布新版本。

## 体验与数据

1. 描述目标或添加物料后点击发送。助手复用首页模型目录和 AgentScope 运行服务，按需追问，返回说明和候选文件。未配置可用模型时提示检查模型。生成不会在 Skills 列表创建记录。
2. 切换到「优化已有 Skill」，搜索并选择自己可编辑的条目。优先读取当前草稿，否则以已发布版本为基础。可以用自然语言或快捷建议调整步骤、更新规则、准备升级。预览包含元数据、文件列表、原文、逐行差异与结果。较大文件可以分段查看。二进制附件原样保留。
3. 点击「确认保存草稿」后使用现有工作区接口保存并做文件检查。更新核对原修订和发布基线。发生冲突时保留预览，需重新核对。只有单独点击「发布新版本」并在弹窗确认，才会创建发布版本。已绑定旧版本的 Agent 保留原绑定。发布后「前往评测」进入评测中心的 Skills 模式。
4. 脚本型 Skill 可手选执行策略，保存后查看入口和包摘要。文件检查和沙箱运行分别展示。已获批的 Python 脚本可在独立禁网节点试运行，输入为 JSON 对象，可取自 `SKILL.md` 的 JSON 代码块。页面展示实际输出，用户可将结果填入对话，核对后再发送。缺少策略、审批、检查工具或运行节点时按提示处理，禁止在工作台或平台宿主机执行脚本。

对话、物料和预览只在当前页面中继续编辑。浏览器每轮发送最近至多六轮问答、当前候选和保留的物料文字。服务端校验内容摘要、模型和工作空间，按上下文预算筛选文本。回复仅允许修改指定字段和文本文件。模型无法决定执行权限、审批或发布。生成回执加密保存在现有请求存储中。提交中断时通过原请求号只读核对，禁止自动重发。详见[接口和错误处理](../../studio-contracts/docs/skill-builder.md)。

## 物料范围

浏览器本地提取，点击文件名可校对、删减。向所选模型提供的物料包括名称和提取的文字。发送前需移除敏感内容。图片识别资源随工作台构建，按需从同源 `/assets/skill-ocr-v1/` 加载。

| 格式 | 处理范围 |
| --- | --- |
| TXT、MD、JSON、CSV、PY、YAML、YML | UTF-8 文本，代码作为参考材料 |
| DOCX、XLSX | Word 正文和表格、Excel 多工作表和公式已缓存的值。不会执行公式、宏或外部引用。旧版 DOC、XLS 需先转换，文档内嵌图片需另传 |
| PDF | 最多 60 页。没有文字的页面尝试 OCR，最多 6 页 |
| PNG、JPEG、WebP | 简体中文和英文 OCR，需核对识别结果。图表含义需补充文字说明 |
| ZIP | 最多 12 个上述文件，限制解压大小和路径，拒绝嵌套 ZIP、加密文件和链接 |

一次对话最多保留 6 份，单份不超过 10 MiB、16,000 字，合计 24,000 字。一个 ZIP 按一份计。完整上下文还包含现有文档及需求，超限时需精简。

## 实现与复验

- 工作台入口在 [SkillsPage](../../studio-web/src/features/resources/SkillsPage.tsx)，交互和物料解析在 [skill-builder](../../studio-web/src/features/resources/skill-builder)，本地识别资源见 [Vite 插件](../../studio-web/config/skill-ocr.ts)。
- Java 在 [WorkbenchModules](../../studio-platform-java/src/main/java/io/agentstudio/platform/bootstrap/WorkbenchModules.java) 接入助手与试运行，复用 Skills 工作区、静态检查、审批、请求回执和[脚本节点](../../studio-contracts/docs/skill-sandbox-execute-v1.md)。没有新增数据库表或迁移。
- 在 `studio-contracts` 运行 `npm test`。在 `studio-web` 运行 `pnpm exec vitest run src/features/resources src/router/__tests__/routes.test.tsx`、`pnpm test:boundaries` 和 `pnpm build`。验证新建、对话追问、物料解析、基线对比、版本冲突、独立发布和只读回执核对。
- [浏览器回归](../../studio-web/tests/browser/skill-builder.spec.ts) 可用 `pnpm exec playwright test skill-builder.spec.ts` 复验。测试在内存中生成 PDF 与 PNG，核对本地提取、文字校对、同源加载和预览阶段的工作区写入次数。
- 在项目根使用模块 JDK、独立构建目录和 Ruff，运行 `./mvnw -B -ntp -pl studio-platform-java -am -Dstudio.build.directory="$BUILD_ROOT" -Dstudio.test.ruff="$RUFF" -Dsurefire.failIfNoSpecifiedTests=false -Dtest=SkillSandboxRunTest,SkillBuilderApiTest,SkillBuilderRuntimeTest,SkillWorkspaceApiTest,SkillExecutionTest test`。使用隔离数据和回环 HTTP 测试替身，覆盖请求范围、审批、修订、失败与重复派发保护。
- 本次合同测试 254 项通过。上述五组 Java 测试在隔离目录中 41 项通过，无跳过。资源和路由测试 113 项通过，复验时直接引用同仓库的 A2UI 契约源码，随后已按锁文件离线同步本地契约。上述结果按模块记录。
- 并行开发中的卡片模块更新后，工作台 `pnpm typecheck`、Vite 生产打包及工作台导航所在的 `StudioShell.test.tsx` 6 项均分别通过。Vite 提示共享 UI 包超过 500 kB。全站单测未在这次更新后整体重跑。
- 本次 Chrome 检查在独立目录构建，使用合成内容和模拟接口，覆盖桌面、窄屏、文件提取、新建、优化、保存、确认发布与试运行回显。Playwright 的物料校对测试通过，随后在当前工作台完整打包产物上复验了上述流程。源码和构建产物范围内的凭据扫描均无发现。Java 通过受控模型和节点验证调用链。真实模型生成质量、真实隔离容器执行和线上部署尚未验收。

## 回退

先停用智能创建入口并核对未确认请求。同步回退工作台子页、物料依赖和构建插件、Java 助手与草稿试运行接线以及对应契约。保留已有工作区、历史版本、审批、回执与审计数据。已经保存的内容仍可在原有 Skills 编辑页管理。不得重放未确认的生成、运行或发布请求。
