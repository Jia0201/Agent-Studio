# 受控程序镜像的构建与分发核对

## 构建范围

在仓库的 `studio-sandbox/` 下使用 Go 1.26.10 和 Docker BuildKit。当前四个目标仅支持 `linux/amd64`。构建脚本固定 Go 的 `GOAMD64=v1`、`CGO_ENABLED=0` 和 Docker 的平台，拒绝冲突的环境变量或参数，构建后回读镜像平台及程序标签。其他架构还需要适配动态加载器、原生库、Python wheel 和 Java 运行环境，分别验收。

- `./build-programs.sh` 在临时目录编译启动器并构建 Shell、Python、Node.js、Java 四个本地镜像。仅接受 `--pull`、`--no-cache`、`--progress=plain` 和 `--progress=auto`。
- `./build-programs.sh --prepare-context 新目录` 仅生成构建上下文。目录须尚不存在，建议放在仓库外的私有临时目录。可独立检查文件清单、Go 启动器和声明文件。
- 离线 Java 使用上述新目录，另放入已验证的 Linux x86-64 JDK 21（含 `legal/` 与 `release`）到 `java-build/opt/java/openjdk/`，把运行时 JAR 及同名 POM 放入 `java-lib/`。按 `Dockerfile.program` 的 [Maven Dependency Plugin 3.8.1](https://maven.apache.org/plugins-archives/maven-dependency-plugin-3.8.1/copy-dependencies-mojo.html#copyPom) 命令生成，保留 `-DincludeScope=runtime -Dmdep.copyPom=true`。确认本地已有 Python 基础镜像，在新目录运行 `docker build --platform=linux/amd64 --target java-offline -f Dockerfile.program .`。交付前核对外部 JDK、JAR、POM 的来源及校验值。

## 依赖维护

节点的 `uv.lock` 和程序镜像分开维护。镜像的 Python 3.12.14 使用 Debian Bookworm 的 glibc 2.36。直接依赖见 `requirements.txt`。安装用 `requirements.lock` 及 pip 的 `--require-hashes --only-binary=:all:`，保留实际选中 wheel 的安装报告。默认移除 PyMuPDF，保留 pdfplumber 和 ReportLab。依赖 `pymupdf` 或 `fitz` 的脚本须迁移或单独完成许可和镜像审批。

使用公开源在独立临时目录维护锁文件。只复制 `requirements.txt`、`requirements.lock`、`package.json`、`package-lock.json`、`saxes-LICENSE.txt` 和 `exceljs.test.cjs`。本次生成使用 uv 0.12.10 和 npm 11.16.0。以下命令保留已满足约束的锁定项，升级时另行指定待更新的包并核对差异。

```sh
uv pip compile --python-version 3.12.14 --python-platform x86_64-manylinux_2_36 \
  --only-binary=:all: --generate-hashes --no-header --no-annotate \
  requirements.txt -o requirements.lock
uv pip install --dry-run --target ./check --python-version 3.12.14 \
  --python-platform x86_64-manylinux_2_36 --only-binary=:all: --require-hashes \
  -c requirements.txt -r requirements.lock
npm install --ignore-scripts --no-audit --no-fund --package-lock-only --os=linux --cpu=x64
npm ci --ignore-scripts --no-audit --no-fund --omit=dev --os=linux --cpu=x64
node --test exceljs.test.cjs
```

Node.js 22.23.2 以 `npm ci` 校验并安装。当前仅为 ExcelJS 4.4.0 覆盖传递依赖 unzipper 0.12.5 和 uuid 11.1.1。构建时在禁网阶段检查 CSV 解析、ExcelJS 多表读写、含 UUID 的条件格式及 ZIP 流式解压。Node.js 24 上用 ExcelJS 的 WorkbookReader 直接流式读取多工作表时出现间歇性失败。默认建议小文件用 workbook.xlsx.load，先在目标镜像中运行 `STUDIO_TEST_STREAM_READER=1 node --test exceljs.test.cjs` 验证流式读取需求。变更锁文件时同步工具环境的直接和传递依赖清单，运行 `uv run --frozen pytest -q tests/test_program_images.py tests/test_programs.py`，再在已授权节点验证四种语言。

Java 使用 [POM](pom.xml) 解析运行库，在线构建和离线构建都必须通过 [JAR 和 POM 摘要清单](java-libraries.sha256)。变更版本时先在空目录按上面的 Maven 命令生成依赖，对照 Maven Central 核对文件来源与许可，再按文件名升序写入 SHA-256、两个空格和文件名。仅接受清单中的 JAR 及同名 POM，任何缺失、多余或内容不同的文件均会阻断打包。同步更新工作台的 Java 环境清单。

## 随镜像保留的材料

公共目录为 `/usr/share/doc/studio-program/`。下列相对路径均从该目录开始。

| 组件 | 材料 |
| --- | --- |
| 项目和启动器 | 项目 `LICENSE`、本说明、`go/` 下的 Go LICENSE、PATENTS、构建信息、标准库依赖表及启动器 SHA-256 |
| 系统库与 Shell | Debian 构建基础镜像的软件包、源包、版本和架构表 `debian-packages.tsv`，`debian/` 下可用的 copyright，`/usr/share/common-licenses/`，`system.sha256` 和 Shell 镜像的 `shell.sha256`。软件包表覆盖基础镜像，范围大于最终复制的文件 |
| Python | `python/` 的约束、带哈希的锁、安装报告、原生库 SHA-256。解释器许可、wheel 的 dist-info、RECORD、上游随包分发的许可及原生库声明留在 `/usr/local/` |
| Node.js | `node/` 的解释器许可和 SHA-256、依赖清单及含 SHA-512 的锁。另补充 saxes 的 ISC 许可。原始包及其声明留在 `/opt/studio/node_modules/` |
| Java | `java/` 的构建 POM、运行时 POM、JAR 和 JDK 原生库 SHA-256、JDK 版本信息。另补充 curvesapi 的 BSD 文本。保留 JDK 的 `legal/` 与各 JAR 内的声明 |

### 补充许可来源

- saxes 5.0.1 的 npm 包标注 ISC，未随包提供独立许可文本。按 [v5.0.1 上游许可](https://github.com/lddubeau/saxes/blob/v5.0.1/LICENSE)补入 [saxes-LICENSE.txt](saxes-LICENSE.txt)。构建时核对 saxes.js 的摘要。isarray 1.0.0 和 hash.js 1.1.7 的 MIT 声明随各自 README 保留。
- curvesapi 1.08 的 BSD-3-Clause 声明来自 [Maven Central 源码包](https://repo.maven.apache.org/maven2/com/github/virtuald/curvesapi/1.08/curvesapi-1.08-sources.jar)内 Graph Builder 源文件的许可头，构建时从[共享声明](../../studio-deploy/notices/licenses/curves.txt)复制为 java/curvesapi-LICENSE.txt。其中 com/graphbuilder/org/apache/harmony/awt/gl/Crossing.java 另标 Apache-2.0。
- [SparseBitSet 1.3](https://repo.maven.apache.org/maven2/com/zaxxer/SparseBitSet/1.3/SparseBitSet-1.3.pom) 按 POM 标注 Apache-2.0，其源码注明工作归属 Paladin Software International, Incorporated，基于 Sun Microsystems, Inc. 的既有工作。Apache-2.0 全文随公共目录 `LICENSE` 交付。

## 分发前仍须核对

1. Python 程序镜像中的 Pillow 13.0.0 仍匹配 [GHSA-rr9w-vmjp-9cg9](https://github.com/advisories/GHSA-rr9w-vmjp-9cg9)，本轮核对时尚无上游修复版。评估使用 ImageMath 的任务，继续执行独立容器隔离和资源限制。上游发布修复后更新锁文件并复测。
2. 以实际镜像和摘要复核上游许可、版权和 NOTICE，检查 Debian、Go、JDK、各语言依赖及 OpenCV、NumPy、SciPy、PDFium 等内嵌组件。按适用条款备齐源码或获取说明。清单与哈希只用于定位文件和复核版本，不能单独证明许可或源码材料齐全。
3. 基础镜像标签及 Maven 传递依赖仍需按实际构建留存摘要并复核来源。完成依赖风险、凭据和镜像层检查及独立 Linux 节点的 runsc 验收后，按经批准的镜像摘要部署。回退时使用上一组已批准摘要与匹配的工具清单。
