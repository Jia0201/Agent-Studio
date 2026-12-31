# 开源发布检查

从包含 `pom.xml` 和 `LICENSE` 的仓库根目录执行。下列脚本只用 Python 3.11 或更高版本的标准库。Windows PowerShell 可把 `python3` 换成 `py -3.11` 或更新版本，把 `./mvnw` 换成 `.\mvnw.cmd`。常规本地开发见[首次安装手册](LOCAL_DEV.md)。

## 只发布源码

保留原仓库及其分支为私有。历史提交可能含开发机路径、个人邮箱、旧部署地址、截图和日志。当前树已经删除的文件仍可能存在于历史中。将审核通过的文件导入一个新的空仓库，可避免把旧提交、标签和历史工作流日志一同公开。不要直接切换私有仓库的可见性。

1. 选定已审核的提交，在单独的干净检出中核对 `git log -1 --oneline` 和 `git status --short`。核对本次预期的修复是否真的在该版本中，包括其他模块新加的文件。
2. 在该检出中执行下面的命令。可用经过核对的提交号或标签替代 `HEAD`。首次执行可省略 `--output`，只检查内容和摘要。
3. 在内部发布记录保存原提交号和命令输出的 SHA-256。复查归档内的说明、测试素材、许可证、第三方声明和示例。对外仅提供已审核 ZIP 或其解压内容，避免复制原目录中的隐藏配置。
4. 建立新的公开仓库时，使用适合公开的提交身份并复核首个提交的文件列表。导出命令不创建远端、不推送、不改写历史。若曾暴露真实凭据，另行撤销和轮换。

```sh
python3 studio-deploy/release_source.py --ref HEAD --output output/agent-studio-source.zip
```

脚本要求当前检出与选定提交相同，并拒绝未提交和未跟踪的非忽略文件。它直接读取 Git 对象，保留可执行位，使用固定时间，不附带 Git 元数据。发现危险路径、软链接、子模块、未审核二进制、个人主目录、已知凭据特征、缺失声明或独立许可摘要不符时停止。唯一允许的二进制是按路径和摘要核准的[视频测试样本](../THIRD_PARTY_NOTICES.md#测试素材)。规则扫描不能代替人工检查。输出已存在时请换新文件名。

## 对照共享依赖

```sh
python3 studio-deploy/release_locks.py output/locks.tsv
```

检查 Web、H5、契约、Pi、沙箱节点和程序镜像的 npm、pnpm、uv 和 Python 输入。按生态、包名和版本合并，保留所有来源模块。相同 npm 制品或同名 uv 文件的校验值冲突会使检查失败。旧版程序镜像只有直接依赖时标记 `direct-only`。这份清单包括开发、测试及特定平台依赖，不能直接当作镜像内容。审阅公告时按具体版本、模块、构建用途、已采用的补丁和实际调用条件分别记录判断。

## 分发 Java 二进制

只在准备分发 Java 服务时执行。准备 JDK 21 和干净的源码目录。默认网关与旧版 Service 的同版本 AgentScope 文件可能不同，使用单独的 Maven 仓库，避免混入本机安装的定制 JAR。

```sh
./mvnw -B -ntp "-Dmaven.repo.local=.local/release-maven" clean verify
python3 studio-deploy/release_java.py --output output/java-notices.zip
```

脚本默认读取各模块的 `target`。若构建指定了 `-Dstudio.build.directory`，将同一目录传给 `--build-root`。请在没有运行服务的独立检出执行构建，尤其要避免清理运行中进程使用的目录。

| 检查对象 | 核查方式 |
|---|---|
| 执行网关 | 核对主程序和完整 `runtime-libs`。以[网关清单](../studio-agent-java/distribution/java.tsv)校验第三方 JAR，另比对同次构建的内部契约。 |
| 平台、知识、MCP、评测、观测 | 按[服务对应表](notices/services.tsv)逐个检查应用内的 JAR。复用网关清单和[补充清单](notices/java.tsv)，内部契约及模型网关与本次构建结果逐字节核对。 |
| 独立许可 | 按[网关来源表](../studio-agent-java/distribution/sources.tsv)与[补充来源表](notices/sources.tsv)核对文本 SHA-256，检查每个 `jar:` 引用实际存在且非空。 |

`java-notices.zip` 收录根目录的 `LICENSE`、原作者署名 `NOTICE`、第三方声明、两份来源表、补充文本与原始 JAR 内识别到的许可、NOTICE 等文件。`applications.tsv` 记录六个应用的摘要，`java.tsv` 列出每个第三方 JAR 的路径、摘要、许可引用和使用模块。请将材料与对应版本一起交付，保留原包内声明。根声明中的相对链接指向配套源码。清单多项、缺项、同名异包或摘要不符时先核对来源和版本，不要自动用本机摘要覆盖清单。

升级依赖时，先在独立目录构建，再核对上游发布件、POM、内嵌数据、许可和署名。共享 JAR 只保留一条摘要。执行网关使用的库归入网关清单，其余新增库归入补充清单。更新服务对应表及涉及的许可文件后，重新运行检查。

### 单独交付一个服务

执行网关依照[网关分发说明](../studio-agent-java/distribution/README.md)生成材料。网关所用的补充许可必须在其自身目录登记，包括共享库的 Unicode 数据等附加声明。

对单个 Spring Boot 服务，可从同一次 Maven 构建的应用及内部依赖生成清单。以知识服务为例，运行以下命令前需完成该模块和依赖的打包。

```sh
python3 studio-deploy/release_java.py --service studio-knowledge-java --output output/knowledge-notices.zip
```

`--service` 可选 `studio-platform-java`、`studio-knowledge-java`、`studio-mcp`、`studio-eval-java`、`studio-observability`。单服务包保留两套来源表和补充文本，应用摘要、第三方 JAR 清单和包内声明仅收录所选应用的内容。上述五个服务的 Dockerfile 都使用 `python:3.12.14-bookworm` 中间阶段离线核对 JAR，将结果放入运行镜像的 `/opt/studio/notices/java-notices.zip`。离线构建需提前备好该基础镜像。与 Maven 产物无关的系统库及其他工具仍需另行核对。

## 仍需按交付内容检查

可选的整会话隔离进程由 `-Psession-probe` 单独构建。按照[隔离节点部署手册](../studio-sandbox/OPERATIONS.md)运行 `--service studio-session-probe`，用同批产物生成该镜像的声明。默认六个服务的声明包不包含可选模块的专用库。

- Web 和 H5 的 `dist/assets/client-licenses.txt` 包含根目录的 `NOTICE` 与 `LICENSE` 原文。部署时保留该文件，并核对最终构建中实际引入的代码、图标、OCR 模型与静态资源，随附相应许可和署名。局部卡片依赖清单覆盖不了整个站点。
- Pi 和 Node.js 需要另外保留 SDK、npm 包及对应 Node.js 发行版材料。Java 声明包不含 Node.js 或 npm 运行目录。
- 核对 MySQL Connector/J 例外条款、Logback 许可选择、公共后缀数据、Unicode 和 RFC 数据、Snappy 原生库等的具体分发条件。旧版 AgentScope Service、镜像各层、沙箱、系统库及工具链按各自发行物复核。
- 核查原始来源、许可版本、修改声明、归属及适用的源码提供要求。存在许可文件、摘要匹配或未命中凭据规则，均不能单独作为公开发布结论。

## 回归检查

```sh
python3 -B -m unittest discover -s studio-deploy -p "test_release*.py"
python3 -B studio-deploy/check_source_secrets.py
```

历史记录和检查范围见[首次全仓复核](../docs/changes/2026-12-29-open-source-readiness.md)。GitHub 的[仓库可见性说明](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/managing-repository-settings/setting-repository-visibility)和[敏感数据处理指南](https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/removing-sensitive-data-from-a-repository)列出了公开和改写历史的影响。
