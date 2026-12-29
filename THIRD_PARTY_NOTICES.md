# 第三方组件与致谢

感谢下列项目及其贡献者。Agent Studio 自有代码使用 [Apache License 2.0](LICENSE)。第三方代码、图标、数据和工具各自适用上游条款。以下按源码随附内容和构建时引入的依赖分列，便于核查具体发行物。

[源码与制品发布检查](studio-deploy/RELEASE.md)说明如何导出不含私有历史的源码、生成依赖清单和核对 Java 声明包。第三方许可文件与自有代码许可一同保留。

## 源码中随附的内容

### 图标和提示词

- [模型图标目录](studio-web/src/features/settings/components/model-icons/)包含 [Lobe Icons](https://github.com/lobehub/lobe-icons) 的 `@lobehub/icons-static-svg` 1.107.0 中的 10 个 SVG，涵盖 Claude、DeepSeek、豆包、Gemini、Kimi、MiniMax、OpenAI、通义千问、小米 MiMo 和智谱。其中 OpenAI、小米 MiMo 调整了配色。[MIT 许可及版权声明](studio-web/public/licenses/lobe-icons.txt)随 Web 静态文件提供。品牌名称和标识归相应权利人所有。
- [20 条中文提示词模板](docs/changes/prompt-templates.zh-CN.json)由 [f/prompts.chat 提示词数据](https://github.com/f/prompts.chat/blob/main/prompts.csv)改写。原始场景名称和 [CC0 1.0 数据许可](https://github.com/f/prompts.chat/blob/main/LICENSE)记录在模板标签中。

### 内置 Skill

[平台内置资源](studio-platform-java/src/main/resources/builtin-skills/)对下列上游内容进行了中文改写和业务适配。各目录保留 `LICENSE.txt`，可在同目录的 `references/` 查看来源和参考资料。

| 上游版本 | 本地用途 | 许可原文 |
|---|---|---|
| [OpenAI Skills · skill-creator](https://github.com/openai/skills/tree/49f948faa9258a0c61caceaf225e179651397431/skills/.system/skill-creator) | 创建与组织 Skill | [Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/skill-builder/skill-creator/LICENSE.txt) |
| [Superpowers · verification-before-completion](https://github.com/obra/superpowers/tree/522986dabe61efd8bee711a6ffe30df679cf6195/skills/verification-before-completion) | 完成前验证，© 2025 Jesse Vincent | [MIT](studio-platform-java/src/main/resources/builtin-skills/skill-builder/verification-before-completion/LICENSE.txt) |
| [Anthropic Skills · frontend-design](https://github.com/anthropics/skills/blob/719bc4d770751e89b8937629f83a2f87bcdef070/skills/frontend-design/SKILL.md) | 视觉设计与配色 | [Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-ui-design/LICENSE.txt) |
| [Impeccable · layout](https://github.com/pbakaus/impeccable/blob/db524262c0fb5816e768eb54929d5ff7bcd0b143/plugin/skills/impeccable/reference/layout.md) | 信息布局 | [Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-layout/LICENSE.txt) |
| [Impeccable · adapt](https://github.com/pbakaus/impeccable/blob/db524262c0fb5816e768eb54929d5ff7bcd0b143/plugin/skills/impeccable/reference/adapt.md) | H5 和触控适配 | [Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-h5-adapt/LICENSE.txt) |
| [A2UI · a2ui](https://github.com/a2ui-project/a2ui/blob/dcc9f1820f6daacb2b8cd78ef2aa630c7f517651/skills/a2ui/SKILL.md) | 卡片结构和交互 | [Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-a2ui-compose/LICENSE.txt) |
| [Agent Skills · code-review-and-quality](https://github.com/addyosmani/agent-skills/blob/702dac3bb2282d8c88c003acb15070e21331cd08/skills/code-review-and-quality/SKILL.md) | 代码质量检查，© 2025 Addy Osmani | [MIT](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-code-quality/LICENSE.txt) |

### 上游补丁和启动脚本

[AgentScope Java v2.0.5](https://github.com/agentscope-ai/agentscope-java/tree/5df96ea7262e9d2e50953cdb1ac01061ff6e6002) 使用 [Apache-2.0](https://github.com/agentscope-ai/agentscope-java/blob/5df96ea7262e9d2e50953cdb1ac01061ff6e6002/LICENSE)。可选的完整服务构建使用[本地补丁](studio-agent-java/patches/)，调整了运行调度、工具加载、对话和事件处理等行为。[组件锁定清单](studio-agent-java/components.lock.json)记录上游提交和 18 个补丁的 SHA-256 值。发布定制版本时应一并标明修改并保留上游许可和声明。

[mvnw](mvnw) 和 [mvnw.cmd](mvnw.cmd) 来自 Apache Maven Wrapper 3.3.4，适用 Apache-2.0。[上游 NOTICE](https://github.com/apache/maven-wrapper/blob/maven-wrapper-3.3.4/NOTICE) 也说明初始实现源自 Hans Dockter 和 Adam Murdoch 编写的 Gradle Wrapper，原作者保留 2007 年版权。

```text
Apache Maven Wrapper
Copyright 2013-2022 The Apache Software Foundation

This product includes software developed at
The Apache Software Foundation (http://www.apache.org/).
```

## 构建时引入的依赖

### Java

版本见[根 POM](pom.xml)、各服务 POM 和沙箱的 [guest-launcher](studio-sandbox/guest-launcher/pom.xml)、[session-worker](studio-sandbox/session-worker/pom.xml)。以下摘录常用组件的许可名称，打包时请以实际解析到的 JAR 和 POM 为准。

| 许可 | 组件 |
|---|---|
| Apache-2.0 | Spring Boot、Spring Framework、MyBatis-Plus、Jackson、Bucket4j、Caffeine、Google ADK、Netty、OkHttp、HikariCP、MinIO Java SDK、Elasticsearch REST Client、Apache Commons CSV、PDFBox、POI、Tomcat、SnakeYAML |
| MIT | MCP Java SDK、Jedis、SLF4J、Java-WebSocket、JTokkit |
| BSD-3-Clause | TwelveMonkeys ImageIO WebP |
| Bouncy Castle Licence | bcprov-jdk18on |
| EPL-2.0 | AspectJ Weaver |
| EPL-2.0 或 LGPL 2.1 | Logback Classic 1.5.38 |
| GPL v2 及 Universal FOSS Exception v1.0 | [MySQL Connector/J 9.3.0](https://repo.maven.apache.org/maven2/com/mysql/mysql-connector-j/9.3.0/mysql-connector-j-9.3.0.pom) |

单独运行的数据库、对象存储、搜索引擎和其他服务适用各自发行版的许可。分发包含 MySQL 驱动的 JAR 或镜像前，应核对该版本例外条款的适用范围。

#### 六个 Java 服务和可选会话探针

[执行网关](studio-agent-java/distribution/java.tsv)记录 246 个第三方 JAR。[其余服务补充清单](studio-deploy/notices/java.tsv)再列 54 个。[服务对应表](studio-deploy/notices/services.tsv)按文件名列出五个 Spring Boot 应用使用的库，含项目自有模块。共 300 个第三方 JAR，其中 74 个由多个服务共用。相同文件仅保留一份摘要和许可索引。独立模型网关库随平台打包，未另算一个可执行服务。

可选的[会话探针](studio-sandbox/session-worker/java.tsv)另有 16 个专用依赖版本。按[与网关的差异表](studio-sandbox/session-worker/gateway-delta.tsv)核对探针的实际运行库，保留它自己的声明包。六个服务与探针合并去重共 316 个第三方 JAR。

[网关许可来源](studio-agent-java/distribution/sources.tsv)和[其他服务许可来源](studio-deploy/notices/sources.tsv)记录上游地址与随仓库文本的 SHA-256。文本统一使用 LF，部分去掉行尾空格。组件对应的 `Apache-2.0` 指向根目录 LICENSE，`jar:` 指向原始 JAR 内的条目，其余标识对应许可目录中的同名文本。多项引用列出保留的材料，使用条件以原始声明为准。

- curvesapi 同时含 Graph Builder 的 BSD 声明和 Apache Harmony 代码。TwelveMonkeys 六个模块使用同一份 BSD 声明。两个 MCP JSON 适配器分别按各自的 SDK 版本保留 MIT 声明。
- OkHttp 的 Public Suffix List 数据保留原包 NOTICE，另附 MPL-2.0。json-schema-validator 的 Unicode 15.0 数据附 2022 年 Unicode 数据许可。Snappy Java 的原生部分另附上游 NOTICE、Snappy 和 Bitshuffle 文本。随附数据来源、原生库、链接例外和源码提供方式仍须按实际制品复核。

#### 知识服务可执行 JAR

知识服务的 `BOOT-INF/lib/` 包含项目内的 `studio-contracts` 和 54 个第三方 JAR。Spring Boot 打包时加入的 `spring-boot-jarmode-tools` 也在清单内。外层 Spring Boot Loader 不计入嵌套 JAR 数量。POI 通过 log4j-to-slf4j 接入 Logback。Unicode 数据声明与执行网关共用同一份材料。

独立构建单个服务时，使用[分发脚本](studio-deploy/RELEASE.md#分发-java-二进制)的 `--service studio-knowledge-java` 选项从本次构建生成声明。保留随包的 LICENSE、NOTICE 和 DEPENDENCIES 等文件。复核依赖时应同时查看发布脚本的材料索引，部分库在上游仓库单独提供许可文本。

可在仓库根目录将下面的代码保存为 `output/check_knowledge_jar.py`，用 Python 3 运行并将待发布 JAR 的路径作为第一个参数。脚本列出实际包名及常见许可文件，便于逐版本比对。文件名检查不会验证条款内容或未随包提供的声明。

```python
import io
import sys
import zipfile
from pathlib import PurePosixPath

with zipfile.ZipFile(sys.argv[1]) as app:
    for path in sorted(app.namelist()):
        if not (path.startswith("BOOT-INF/lib/") and path.endswith(".jar")):
            continue
        with zipfile.ZipFile(io.BytesIO(app.read(path))) as lib:
            names = sorted(name for name in lib.namelist() if not name.endswith("/")
                           and PurePosixPath(name).name.upper().split(".")[0] in
                           {"LICENSE", "NOTICE", "COPYING", "DEPENDENCIES", "THIRD-PARTY"})
            print(PurePosixPath(path).name, *names)
```

### Web、移动端、契约和 Pi

按 [Web](studio-web/pnpm-lock.yaml)、[移动端](studio-mobile/pnpm-lock.yaml)、[契约](studio-contracts/package-lock.json)、[Pi](studio-agent-java/pi-native/package-lock.json) 四个子项目安装的包元数据汇总。排除内部包后，直接运行依赖共 43 项，按名称和版本去重得到 36 项。此表不含开发依赖和传递依赖。

| 包元数据中的许可 | 包名及版本 |
|---|---|
| Apache-2.0 | `@a2ui/react@0.17.1`、`@a2ui/web_core@0.18.0`、`class-variance-authority@0.7.1`、`pdfjs-dist@6.2.108`、`tesseract.js-core@6.0.0`、`tesseract.js@6.0.1` |
| BSD-3-Clause | `@zip.js/zip.js@2.8.20` |
| ISC | `lucide-react@1.43.0` |
| MIT | `@codemirror/commands@6.11.1`、`@codemirror/lang-json@6.0.2`、`@codemirror/lang-markdown@6.5.2`、`@codemirror/lang-python@6.2.1`、`@codemirror/language@6.13.1`、`@codemirror/state@6.7.6`、`@codemirror/view@6.43.15`、`@earendil-works/pi-ai@1.12.0`、`@earendil-works/pi-coding-agent@1.12.0`、`@radix-ui/react-dialog@1.1.15`、`@radix-ui/react-popover@1.1.15`、`@radix-ui/react-slider@1.3.6`、`@radix-ui/react-slot@1.3.3`、`@radix-ui/react-tooltip@1.2.8`、`@tanstack/react-query@5.102.8`、`@tesseract.js-data/chi_sim@1.0.0`、`@tesseract.js-data/eng@1.0.0`、`clsx@2.1.1`、`react-dom@19.2.8`、`react-hook-form@7.87.0`、`react-markdown@10.1.0`、`react-router@8.5.4`、`react@19.2.8`、`remark-breaks@4.0.0`、`remark-gfm@4.0.1`、`tailwind-merge@3.6.0`、`zod@3.25.76`、`zod@4.6.7` |

Web 与 H5 的 A2UI 使用 Zod 3.25.76（© 2025 Colin McDonnell，[MIT](studio-contracts/patches/zod-LICENSE.txt)）。两端通过同一份[本地补丁](studio-contracts/patches/zod@3.25.76.patch)在数组或集合超过声明上限时提前结束解析。共享契约独立使用 Zod 4.6.7。

[卡片构建插件](studio-contracts/typescript/a2ui-licenses.ts)在两个站点中分别生成 `dist/assets/a2ui-licenses.txt`，保留实际打包的卡片依赖版本、署名和许可原文。其他打包模块的许可见 `dist/assets/client-licenses.txt`。独立部署任一站点时，请随静态文件一同分发。

Web 使用 PDF.js 6.2.108 兼容构建及对应 worker。构建中内嵌的 core-js 3.49.0 使用 MIT 许可。请同时保留 [PDF.js 兼容构建声明](studio-web/public/licenses/pdfjs-compat.txt)，构建后的路径为 `dist/licenses/pdfjs-compat.txt`。

[OCR 构建插件](studio-web/config/skill-ocr.ts)会将 Tesseract worker、核心 WebAssembly 脚本、简体中文与英语模型及部分许可文件复制到 `assets/skill-ocr-v1/`。请保留其中的 worker、核心及 zip.js 许可。两份 `@tesseract.js-data` 包的元数据标记为 MIT，其中的[两份语言模型](https://github.com/naptha/tessdata/tree/806cd9adc8c6e8abc11c782db1818c990576bebc/4.0.0_best_int)与上游文件摘要一致。构建时核对压缩文件的 SHA-256，并随模型保留 `tessdata-LICENSE.txt`（Apache-2.0）。

### 沙箱程序和原生运行库

[沙箱服务](studio-sandbox/pyproject.toml)在 Python 3.12 上使用 FastAPI 0.170.3、Pydantic 2.11.9（MIT）及 HTTPX 0.28.1、Uvicorn 0.37.0（BSD-3-Clause）。[uv.lock](studio-sandbox/uv.lock)记录该服务的解析结果。沙箱内执行用户程序的环境由 [Dockerfile.program](studio-sandbox/Dockerfile.program)另行组装。

- [Python 执行环境](studio-sandbox/guest-launcher/requirements.txt)的 14 个直接依赖和传递依赖使用[哈希锁](studio-sandbox/guest-launcher/requirements.lock)。默认镜像不再打包 PyMuPDF。PDF 提取和生成使用 pdfplumber、ReportLab。需核对各 wheel 随附的原生组件许可。
- Node.js 执行环境使用[独立清单](studio-sandbox/guest-launcher/package.json)和[锁文件](studio-sandbox/guest-launcher/package-lock.json)。镜像保留 Node.js 与已安装包的许可文件，另附 ExcelJS 传递依赖 saxes 5.0.1 的 [ISC 许可](studio-sandbox/guest-launcher/saxes-LICENSE.txt)。沙箱 Java 程序的库独立于六个服务，按[构件摘要](studio-sandbox/guest-launcher/java-libraries.sha256)核对，许可材料见[程序镜像说明](studio-sandbox/guest-launcher/IMAGES.md)。
- [程序镜像](studio-sandbox/guest-launcher/IMAGES.md)附带 Go 启动器的工具链、包清单和许可，Debian 版权材料及各语言特有组件记录。节点服务镜像另含 uv 0.12.10 和 Docker CLI 27.5.1。镜像分发前逐项核对基础镜像、工具链、dash、coreutils、解释器、原生库、JDK 和第三方包的许可与适用的源码获取说明。

## 测试素材

[视频测试样本](studio-platform-java/src/test/resources/media/video.mp4)是由 [FFmpeg](https://ffmpeg.org/) 7.1 的颜色源生成的 16×16 单帧纯黑视频，无音轨、外部媒体或用户数据。仅用于容器结构识别和文件传输测试。运行测试无需安装 FFmpeg。复现时在空目录中执行以下命令。

```sh
ffmpeg -f lavfi -i color=c=black:s=16x16:r=1 -frames:v 1 -an -c:v mpeg4 -pix_fmt yuv420p -fflags +bitexact -flags:v +bitexact -map_metadata -1 -movflags +faststart video.mp4
```

当前视频样本为 840 字节，SHA-256 为 `791e5d0f310cb14358687f29527ef99a2fb4982634aa8f3cf4a784b76feac882`。更新样本时需要重新复核和更新发布检查。

## 发布前复核范围

本清单覆盖当前源码中识别的第三方资源、补丁和上述依赖。源码目录未发现单独提交的字体、JAR、WebAssembly 二进制文件或原生动态库。发布静态站点、可执行 JAR 或容器时，请按每个制品生成依赖清单，核对传递依赖、资源文件和镜像各层并随附相应声明。

## Lucide 与 Feather 的版权和许可

`lucide-react@1.43.0` 的 `LICENSE` 同时列出 Lucide 与源自 Feather 的图标。以下为该包随附原文。

```text
ISC License

Copyright (c) 2026 Lucide Icons and Contributors

Permission to use, copy, modify, and/or distribute this software for any
purpose with or without fee is hereby granted, provided that the above
copyright notice and this permission notice appear in all copies.

THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES
WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR
ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN
ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF
OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.

---

The following Lucide icons are derived from the Feather project:

airplay, alert-circle, alert-octagon, alert-triangle, aperture, arrow-down-circle, arrow-down-left, arrow-down-right, arrow-down, arrow-left-circle, arrow-left, arrow-right-circle, arrow-right, arrow-up-circle, arrow-up-left, arrow-up-right, arrow-up, at-sign, calendar, cast, check, chevron-down, chevron-left, chevron-right, chevron-up, chevrons-down, chevrons-left, chevrons-right, chevrons-up, circle, clipboard, clock, code, columns, command, compass, corner-down-left, corner-down-right, corner-left-down, corner-left-up, corner-right-down, corner-right-up, corner-up-left, corner-up-right, crosshair, database, divide-circle, divide-square, dollar-sign, download, external-link, feather, frown, hash, headphones, help-circle, info, italic, key, layout, life-buoy, link-2, link, loader, lock, log-in, log-out, maximize, meh, minimize, minimize-2, minus-circle, minus-square, minus, monitor, moon, more-horizontal, more-vertical, move, music, navigation-2, navigation, octagon, pause-circle, percent, plus-circle, plus-square, plus, power, radio, rss, search, server, share, shopping-bag, sidebar, smartphone, smile, square, table-2, tablet, target, terminal, trash-2, trash, triangle, tv, type, upload, x-circle, x-octagon, x-square, x, zoom-in, zoom-out

The MIT License (MIT) (for the icons listed above)

Copyright (c) 2013-present Cole Bemis

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
