# 2026-12-15 已有附件管理与按需图片识别

## 使用与范围

在工作台「观测中心 → 模型记录 → 我的附件」（`/observability/history`）查看当前工作空间内本人的已有图片、音频。选择图片后可预览、下载、删除或查看最近 20 次识别。音频可播放、下载和删除。删除需二次确认。上传、预览和查历史均不会触发识别。

| 选择 | 行为 |
|---|---|
| 本地 OCR | 平台本机提取简体中文和英文，不调用模型。默认未配置，须先按下文准备运行环境 |
| 视觉问答 | 必须选择支持聊天和视觉的部署，输入问题，确认开始识别。向该部署发送问题和图片，可能计费 |
| 同时识别 | 同一次请求依次完成 OCR 和视觉问答，分别返回状态和正文。OCR 故障不影响授权有效的视觉调用，模型失败也不丢弃 OCR 结果 |

- 图片按原服务校验 PNG、JPEG 或 WebP（需解码器），识别限 32 MiB 和 2000 万像素。OCR 将长边限制在 2400 像素，单进程最多两路 OCR，每次 Worker 最多约 55 秒。每路结果限制 65536 个 UTF-16 码元。空图、超时或环境缺失均明确报错，不自动替换处理方式。
- 视觉模型只在用户或上游授权明确选择时使用。提交后冻结模型、供应商和凭据修订，派发前复核。复用平台模型请求适配与凭据过滤，仅将安全计数留在识别记录中，没有额外对话、模型操场运行或全局用量统计记录。
- 取消会记录状态并尝试终止本机 Worker 或模型连接，已发出的调用仍可能计费。跨实例无法保证立即断开。超过五分钟仍未完成的请求查询显示结果待确认，禁止自动重试。后续可查历史核对。删除沿用原有逻辑删除，当前原件和识别历史停止对外提供，旧固定引用、存储对象及加密记录仍保留。

## 接入

[统一合同、JSON 正反例和 Agent 接线](../../studio-contracts/docs/asset-analysis-v1.md) · [接口实现](../../studio-platform-java/src/main/java/io/agentstudio/platform/models/AssetLibraryApi.java) · [服务端适配](../../studio-platform-java/src/main/java/io/agentstudio/platform/models/AssetAnalysisService.java) · [工作台客户端](../../studio-web/src/features/assets/service.ts)

1. 工作台复用原 `ModelAssets` 及已配置的私有 MinIO 桶。通过 `/api/asset-library` 列表及内容接口按版本访问，支持私有单段 Range、下载。写请求携带 id、sessionId、revision、versionId、sha256，检查租户、空间、本人和资产会话。未改上传与原 `/api/artifacts`。识别记录复用 `studio_biz_request_view`，范围隔离、按请求号幂等，结果以平台资源密钥加密。
2. Agent 文件独立使用 `AssetAnalysisService.analyzeAuthorized(actor, ref, reader, options, cancelled)`。调用方必须在服务端从可信运行上下文生成引用，检查本轮文件、操作方式和模型许可，并在 reader 中每次重新核验。不能把会话文件 ID 转成工作台资产授权。服务核对身份、实际长度、SHA-256、图片格式及尺寸，不复制原件。只提供 Java 入口，工具注册、文件通道接线、渠道授权和消息回显由各自负责方完成。
3. 后续 PDF、Word、Excel 的 Skill 可使用会话文件通道的本轮授权读取回调。工作台已有图像或音频，受信 Java 调用方可复用 `AssetLibrary.requireReady(actor, pin)` 和 `read(actor, pin, maxBytes)`。当前未引入文档解析、视频、自动入库或脚本执行。

## OCR 配置

[独立依赖准备、诊断及部署说明](../../studio-platform-java/tools/asset-ocr-runtime.md)。需 Node ≥22.12、pnpm 10.32.0 和匹配锁文件的离线缓存。在项目根执行，目标须为空或不存在。

```sh
runtime="$PWD/.local/asset-ocr"
node studio-platform-java/tools/asset-ocr-runtime.cjs prepare "$runtime"
export STUDIO_ASSET_OCR_NODE="$(node -p 'process.execPath')"
export STUDIO_ASSET_OCR_MODULES="$runtime/node_modules"
node studio-platform-java/tools/asset-ocr-runtime.cjs check "$runtime"
```

两项仅由平台进程使用。预览启动器已加入平台透传列表，Spring 启动配置读取 `STUDIO_` 前缀。路径必须为绝对路径，模块目录由部署方只读维护。现有平台容器镜像未内置 Node 或依赖，部署时需提供适配目标系统的运行时和完整目录。此变更不修改镜像或已运行进程。

## 验证与回退

可使用合成数据和随机回环端口复测。Maven 测试使用 JDK 23，OCR 实测需要中文字体，Node 独立测试使用已安装的工作台依赖。下面的两个 `studio.test.ocr.*` 参数仅用于测试，未指定时跳过依赖本机 OCR 的集成用例。

```sh
node --test studio-contracts/test/asset-analysis.test.mjs studio-platform-java/src/test/asset-ocr/recognize.test.cjs
(cd studio-deploy && python3 -B -m unittest test_preview_environment)
mvn -o -pl studio-platform-java -am -Dstudio.build.directory="$PWD/.local/asset-verify/java" \
  -Dstudio.test.ocr.node="$STUDIO_ASSET_OCR_NODE" -Dstudio.test.ocr.modules="$STUDIO_ASSET_OCR_MODULES" \
  -Dtest=AssetLibraryTest,AssetLibraryApiTest,AgentImageAnalysisTest,AssetOcrTest,AssetMinioTest,ModelAssetsTest,ArtifactApiTest \
  -Dsurefire.failIfNoSpecifiedTests=false package
(cd studio-web && pnpm test:boundaries && pnpm exec vitest run src/features/assets --no-cache)
(cd studio-web && pnpm run typecheck && pnpm exec vite build --outDir ../.local/asset-verify/web-build)
```

### 本次验收

- 原工作树使用独立输出目录 Maven 离线打包，6 组 28 项测试通过。检查了平台 JAR 的接口、Worker 及内嵌合同。随后增加 MinIO SDK 模拟存储和 Agent 双语实测，使用同一打包产物的类路径、单独编译的新增测试与独立 OCR 依赖目录，JUnit 7 组 30 项通过，无跳过。两组数量有重叠。
- 使用 H2 投影、内存对象存储、真实 MinIO SDK 对本机模拟对象存储及模拟 SSE 视觉模型。已验工作台认证 HTTP、版本和所有者拒绝、分段读取、软删除、授权撤销、重复提交、模型变更、取消、受控 OpenAI 格式请求实际图片及两路独立失败。Agent 调用未产生模型资产副本。
- Node 合同 2 项、真实 OCR 4 项、预览环境 9 项通过。用独立进程和合成配置调用 Spring 平台配置工厂，验证默认缺省和配置后实际识别「中文识别测试 STUDIO 2026」。离线安装检查了 15 个依赖包。覆盖缺包、数据损坏、空图、超时与取消清理。
- Web 附件组件测试 4 项、边界测试 12 项及 Vite 生产构建通过。早期构建遇到并行中的体验卡片和 A2UI 类型错误。随后在原工作树分别复测应用、Node 两个 tsconfig，独立增量目录下均通过。隔离浏览器使用真实组件和模拟接口验证 1920、1440、375、320 像素宽度，覆盖图片和音频预览、下载、三种识别、取消、历史和二次确认删除。截图仅保存在本机忽略目录 `.local/asset-ui-Vz82anpG/`。源码与独立 Web 构建、平台 JAR 文本资源的凭据规则扫描未发现命中，二进制不在扫描范围。

### 2026-12-15 云端测试环境实测

按用户指定的云端测试连接复核，并获准使用临时合成图和独立测试记录。验证进程复用本机私有配置，使用当前构建的 Java 处理代码和独立回环 HTTP 端口。未切换或重启共享服务，未建桶、建库或迁移表。脱敏执行结果保存在本机忽略目录 `.local/asset-verify/round1.log`。

| 检查 | 实际结果 |
|---|---|
| MySQL 8.0.46 | 认证成功，平台结构和模型事件分片检查通过，真实附件查询与回执字段可用。检查时有 11 个资产会话，模型资产为 0 |
| MinIO | 存活、就绪、集群读写健康接口均为 200。匿名桶 HEAD 及零条列举均为 403，签名 HEAD 通过 |
| 真实上传与读取 | 合成图通过原 multipart 接口上传返回 201，SHA-256 一致。列表、预览、下载与旧接口通过，分段读取 206 且内容一致。匿名 401，错误版本 409。未主动提交前无识别记录或模型请求 |
| 识别与历史 | 真实本地 OCR 读出「中文识别测试 STUDIO 2026」。视觉问答和综合模式在受控回环模型端核对原图字节。三种模式各保存一条记录，同请求号重放返回原结果，模型共调用两次 |
| 软删除和验后清理 | 两次逻辑删除均成功，内容和识别历史均返回 404，逻辑删除时原对象仍可用。随后整体回滚 MySQL，独立连接复核测试租户、用户、资产会话、资源和回执均为 0。按本次唯一路径核对图片内容后清理该对象，复查已不存在 |

测试使用一个可回滚的外层事务，各内部事务用保存点隔离，未验证提交后跨进程留存。测试环境 MySQL 使用 TLS 加密，自签证书未做服务器身份校验。MinIO 使用指定的 HTTP 签名请求，传输不具备 HTTPS 保密性。生产接入仍需可信证书、校验对端身份与最小权限凭据。

未验证付费视觉供应商、外部渠道身份接线、跨实例终止、容器运行时和浏览器至真实后端的全链路。未接管 Agent 工具、对话上传、Skills、沙箱或知识库，未部署。

### 回退

先停止新识别并检查未确认任务，再撤去 Records 页面入口、WorkbenchModules 的 AssetLibraryApi 注册、两个预览变量透传及本功能新增代码。还原两项平台配置并重启平台。保留历史对象、平台资源密钥和加密回执，无需库表或桶变更。
