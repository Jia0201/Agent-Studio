# 执行网关分发材料

默认执行网关只使用 Maven Central 的 AgentScope 2.0.5。正式打包在干净的源码目录执行，使用独立 Maven 仓库，避免旧服务在相同坐标下安装的补丁版覆盖官方 JAR。

```sh
./mvnw -B -ntp -Dmaven.repo.local="$PWD/.local/runtime-maven" -pl studio-agent-java -am -Dmaven.test.skip=true package
python3 studio-agent-java/distribution/assemble.py
```

Python 需要 3.11 或更高版本。分发时将 `target/notices`、`target/runtime-libs` 和 `target/studio-agent-java-0.1.0.jar` 一并提供。若同包分发 Pi 和 Node.js，在全新的源码目录先完成上面的 Maven 构建，用以下命令替代上面的 Python 命令。传入所用 Node.js 发行包中的 LICENSE 文件。

```sh
npm --prefix studio-agent-java/pi-native ci --omit=dev --ignore-scripts --no-audit --no-fund
python3 studio-agent-java/distribution/assemble.py --node-license "$NODE_HOME/LICENSE"
```

Docker 的 `runtime` 目标自动执行包含 Pi 的核对，材料在 `/opt/studio/notices`。保留原始依赖包、包内全部版权、NOTICE、LICENSE、依赖声明及随附数据许可。

- `java.tsv` 记录每个第三方运行库的 Maven 相对路径、SHA-256 和许可文本位置。可在 https://repo.maven.apache.org/maven2/ 下按该路径核对。内部 studio-contracts 与网关共用项目许可。
- `npm.tsv` 记录随 Pi 安装的包。安装时由 npm ci 核对锁文件的 integrity，打包时再比对实际集合、版本与许可标识。
- `Apache-2.0` 使用本目录的 LICENSE。`jar:` 和 `package:` 分别指原 JAR 和 npm 包内的文件。其他标识对应 `licenses/<标识>.txt`，来源与文本摘要见 `sources.tsv`。多重许可组件保留原包中的选择及声明，表中仅索引随附文本。
- 网关和其他服务共用的库在这里登记完整的许可引用，包括数据文件。例如 `json-schema-validator` 引用 Unicode 数据，网关和全仓分发包都随附 `licenses/icu.txt`。网关单独打包时只使用本目录的清单与补充材料。
- 升级时逐项核对上游版本、来源、许可、署名和实际产物后更新清单。禁止按未知本地 JAR 自动接受新摘要。若构建目录已有 notices，请使用新的隔离目录重新构建。

这里覆盖默认执行网关的 Java 运行库及可选 Pi。旧版 AgentScope Service、基础镜像、操作系统依赖、源码提供方式和具体分发条件仍须按交付物单独审核。根目录第三方声明中的相对路径对应源码仓库。

## 无历史源码包

在源码仓库根目录按[开源发布检查](../../studio-deploy/RELEASE.md)执行 `python3 studio-deploy/release_source.py --ref HEAD --output output/studio-source.zip`。原命令 `python3 studio-agent-java/distribution/source_snapshot.py HEAD output/studio-source.zip` 也会调用同一导出逻辑。两种入口都要求在已审核提交的干净检出中执行，核对许可来源与摘要，拒绝未审核的二进制文件。导出的归档不含 Git 历史、作者或提交注释。

公开源码时仅使用复核通过的归档内容。原仓库历史仍在私有仓库中，不要将原仓库改为公开或将其引用推到公开仓库。未提交的改动不会进入此命令的输出。
