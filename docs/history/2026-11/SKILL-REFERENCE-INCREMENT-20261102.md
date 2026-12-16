# Skill 固定版本参考文件增量

此增量接续 EXPERIENCE-WORKSPACE-INCREMENT-20261102.md；单独构建和留证，不替换上一批冻结产物或共享进程。

## 实现边界

- 页面保存的文件包继续由现有 MySQL 资源版本和私有 MinIO 归档管理，没有新增表。
- `SkillRuntimeFiles` 重新验证租户、空间、所有者和固定资源修订，校验资源内容摘要、归档摘要、文件索引及 SKILL.md 内容；读取对象的 key 由身份和摘要生成，不接受浏览器提供对象路径。
- `DefinitionCompiler` 将固定版本参考文件送入官方 definitionFiles。UTF-8 文本原样传递，非 UTF-8 字节采用官方资源文本中的 base64: 编码，不宣称模型已理解图片或二进制。
- 官方 2.0.4 的 DefinitionStoreSkillRepository 和 SkillLoadTool 负责实际读取。只开放已有 load_skill_through_path，资源无 originDir，不增加宿主文件或 Shell 权限。
- 编译缓存的既有键保持不变，已生成的 Agent 定义和历史会话不悄悄补写。需要使用参考文件的应用需产生新配置版本。
- `runtimeAttachments` 需要平台编译器、文件存储适配及显式 `STUDIO_SKILL_REFERENCES_ENABLED=true`；该开关默认关闭，只有匹配的官方数据面补丁实际加载并验证后才启用。`runtimeVerified` 仍为 false。脚本执行能力仍为 false，静态检查不执行上传代码。
- 官方发布会排除 sessions、memory、logs、artifacts、inputs、outputs 等目录及 *.log.jsonl；官方路径处理也不允许 .. 子串。草稿可保存这些普通文件名，发布返回可定位错误，不静默删文件或自动改路径。
- 多成员资源读取依赖 studio-agent-java 的后续固定团队补丁；共享运行服务未加载该补丁，不能把 SDK 测试称为线上多团队验收。

单文件 1 MiB、单个 Skill 文件内容 2 MiB 限制不变。新增一次 Agent/团队编译后的 definitionFiles UTF-8 JSON 总预算 8 MiB（包括 Base64 和团队清单），超出明确返回 413 SKILL_DEFINITION_BUDGET_EXCEEDED，在上传官方工作空间前拒绝。按文件累加编码字节，避免每加一个文件都重新序列化整个包。响应 limits.maxDefinitionBytes 暴露该独立限额。官方 resolve 专用接收缓冲需配套升级，不能仅以 CP 接受上传判断链路完整。

## 主要文件与合同

平台：SkillRuntimeFiles、DefinitionCompiler、OfficialServiceClient、SkillWorkspaceChecks、Main；新增回归 SkillRuntimeFilesTest。
合同：fixed-team.v1.schema.json、fixtures/fixed-team.json、typescript/skill-workspace.ts。安全文件路径与正反例由 Java 和 Node 共用。runtimeAttachments 类型由字面 false 放宽为 boolean，接口路径未变。
构建：studio-contracts 支持 studio.build.directory 指定隔离输出，默认 target 保持原样。

## 验证记录

- Node 合同 119 项、Java 合同 11 个方法通过；Java 方法内使用同批正反例。
- 平台首次全量 234 项中 230 项通过，4 个新用例因测试 Agent 缺少必填提示词提前失败。补齐 fixture 后新用例 7 项通过，未放宽生产校验。
- 随后增加默认关闭开关和总预算，最终相关 55 项全部通过且 package 成功；当前 235 项 XML 报告聚合无失败、错误或跳过。这是全量加定向复验，不是单次全量 235 项运行。
- 最终验证期间平台/合同源文件指纹未变化。候选平台 JAR SHA256：`3a7f965658f53eea7ab66def70bb096b3b5efe917db1754af9ad1a1d9518e13b`。
- 官方适配隔离构建 package 成功，10 项方法通过（官方 loader 2、固定仓库 2、主从执行 3、配置大文件读取 3）；真实 AgentScope 执行机制使用受控模型和只读 MCP，未进行 Live 厂商验证。证据为 `studio-agent-java/verification/skill-package-build-20261102.json`。
- 页面线程对新预算提示完成类型检查和构建，未进行最新浏览器视觉验收。

原始日志位于 studio-deploy/evidence/skill-references-20261102/，包括第一次普通 target 测试类缺失、测试 fixture 失败与最终回归记录，不删除失败证据。

可复制的本地构建命令（不启动服务）：

```sh
cd /Users/ahs/project/Agents/AI-Studio/project
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
 .local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
 -s .local/toolchains/mcp-java/settings.xml \
 -Dmaven.repo.local=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/mcp-java/repository \
 -Dstudio.build.directory=/Users/ahs/project/Agents/AI-Studio/project/.local/verification/skill-reference-20261102/platform \
 -Dstudio.test.ruff=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/skill-checks/bin/ruff \
 -f studio-platform-java/pom.xml package
```

上面命令会完整重跑；本轮实际分批命令与结果以对应日志为准。首次本地构建需先按工程 README 安装同版本 studio-contracts。

## 加载与回退

尚未替换共享服务。上一批已验证平台 SHA256 113a6559d1daa10922900e8b50c29d9d43e60b1fe7e41889c1e6463f9c25d29b 保留；本增量产物只写 .local/verification/skill-reference-20261102/。平台/MCP 重启需按已提出的确认执行，官方执行服务补丁单独验收和切换；不启用旧平台，不重放未知运行。
停用新参考文件能力需恢复上一批平台产物，并保留新版本、已有官方 Agent/会话及全部证据。不得将已经使用新文件的新会话重新绑定到旧定义；不删除资源归档或编译缓存来强制回退。
