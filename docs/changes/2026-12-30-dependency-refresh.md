# 2026-12-30 共享依赖升级与打包复核

本次在私有开发分支合入[执行底座](2026-12-30-agent-runtime-readiness.md)、[沙箱](2026-12-30-sandbox-readiness.md)、[卡片](2026-12-30-a2ui-open-source.md)、[知识图谱](2026-12-30-knowledge-graph-interaction.md)和 [Skill 评测](2026-12-30-skill-evaluation-live.md)的并行修复。自有代码使用 Apache-2.0，外部组件保留[各自的许可和致谢](../../THIRD_PARTY_NOTICES.md)。

## 升级内容

| 范围 | 变更 | 复核重点 |
|---|---|---|
| Java 服务 | Spring Boot 4.0.11 统一管理 Spring、Tomcat、Netty 和 Jackson。统一 OpenTelemetry 1.69.1，更新 Bouncy Castle 1.87、MinIO 8.6.0 和 HttpClient 5.6.6 | 使用独立 Maven 仓库，校验 AgentScope 官方构件。知识服务经 log4j-to-slf4j 接入 Logback |
| Pi | 官方 SDK 从 1.10.0 升到 1.12.0。运行时目录和就绪检查按实际版本判断 | 保留已存会话的引擎标识。受控会话在旧版创建、新版恢复、再切回旧版后仍能读取原会话 |
| Web、H5、契约 | Vite 8.3.7、Vitest 5.0.3、共享契约 Zod 4.6.7。Web 使用 PDF.js 6.2.108 的兼容构建 | 两端锁文件安装、类型检查和生产构建。核对 PDF worker、OCR 数据摘要和客户端内嵌许可 |
| 沙箱 | 更新节点与程序环境的 Python、Java 依赖，补齐程序镜像的锁文件和摘要 | 分开核对节点、可选会话探针和各语言程序镜像。探针按实际运行库单独生成声明 |

## 依赖公告复核

按[发布检查](../../studio-deploy/RELEASE.md)导出锁文件清单和 Java 运行库清单，合并会话探针及[沙箱 Java 程序库](../../studio-sandbox/guest-launcher/java-libraries.sha256)。按生态、包名、版本去重，使用 [OSV 批量接口](https://google.github.io/osv.dev/post-v1-querybatch/)查询公开组件。包含开发依赖和平台可选包，未覆盖基础镜像、操作系统或所有内嵌代码。

| 生态 | 核对版本数 | 匹配公告的版本数 |
|---|---:|---:|
| Maven | 319 | 0 |
| npm | 593 | 1 |
| PyPI | 58 | 1 |
| 合计 | 970 | 2 |

六个 Java 服务使用 300 个第三方 JAR。可选探针增加 16 个独有版本，沙箱程序库增加 3 个。统计范围较上次扩大，因此不能直接用两次命中数之差计算已修复漏洞数。

- [Zod 3.25.76](https://github.com/advisories/GHSA-mrhx-c7xc-m3w5) 由两端 A2UI 共用。保留[有界数组与集合的补丁](../../studio-contracts/patches/zod@3.25.76.patch)及 ESM、CommonJS 回归，版本查询仍命中。更换兼容上游版本时需要同步更新两份锁文件，再复测大小限制。
- [Pillow 13.0.0](https://github.com/advisories/GHSA-rr9w-vmjp-9cg9) 在可选 Python 程序环境中。核对时公告尚未列出已修复的发行版本。保持隔离执行，发布镜像前复查上游、更新哈希锁并重跑程序测试。

## 复现和回退

先按[依赖手册](../../studio-deploy/DEPENDENCIES.md)安装锁定版本，在独立检出中执行 Maven 验证和前端测试。生成源码归档和各服务声明时对照[发布检查](../../studio-deploy/RELEASE.md)。探针和默认网关的传递依赖不同，不能复用同一套声明。保留两端构建输出中的许可文件、根许可证及声明。

回退时按同一提交恢复各服务、客户端、契约、对应的 Pi 进程与 SDK、沙箱镜像和许可清单。已有 Pi 会话不需改写。发布前还需 Windows 实机安装、完整镜像构建与分发材料复核。私有历史不随源码归档发布。
