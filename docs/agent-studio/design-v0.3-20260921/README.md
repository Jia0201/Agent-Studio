# Agent Studio v0.3 · 设计交付包

2026-09-21 · 设计评审稿 · 仅设计资料，不是功能实现或上线报告。

## 2026-09-22 · 开始建设请先读这里

当前施工入口：[整体建设与代码指向](IMPLEMENTATION-ENTRY.md) → [实施前置修正](IMPLEMENTATION-CORRECTIONS.md) → [WP-00～WP-12工作包](WORK-PACKAGES.md) → [可复制开工指令](AGENT-START-PROMPTS.md)。

新增交接资料覆盖全项目，不仅数据库。上轮审计发现草稿绑定、资产格式/幂等、事件顺序和执行接管需修正；实施修正文档优先于下方旧逻辑设计。尚未生成或执行实际迁移，不能把本目录当成已上线实现。先由WP-00冻结合同，再按工作包开发。

## 2026-09-22 · v0.4底座与元数据补充（最新约束）

页面确定沿用现有React/Vite工程；后端并入现有MySQL、Redis和MinIO，不新增平行存储实例。实施前先读 [底座设计 FOUNDATION.md](FOUNDATION.md) 和 [元数据设计 METADATA.md](METADATA.md)，其中现有表映射与存储决定优先于v0.3泛化描述。

项目空间映射已有workspaces；已有deployments是模型配置，不是Agent部署；新增agent_*表与独立Agent任务队列，但仍在同一数据库、Redis和MinIO体系内。只补充设计，未实施迁移。原型V编号不变；Canva仍为v0.3评审稿，新增数据关系图见补充文档，未声称Canva已同步。

## 推荐阅读顺序

1. [Canva：16页产品原型 · 布局校正版](https://www.canva.com/d/p-yIwKWCkvb95TI)
2. [详细 PRD](PRD.md)：逐页目的、字段、操作、生效规则、异常与验收。
3. [技术架构文档](ARCHITECTURE.md)：组件职责、AgentScope复用边界、数据、接口、隔离、恢复与发布。
4. [Canva：8张软件架构图](https://www.canva.com/d/GEXSFzO6M2j-qki) 或 [本地架构图阅读页](architecture-gallery.html)。
5. [原型—PRD—验收映射表](TRACEABILITY.md)：V01–V16 → FR-01–FR-16 → AC-01–AC-32。

## Canva设计标识

| 用途 | 设计ID | 内容 |
|---|---|---|
| 当前原型 | DAHV1uP2v44 | 16页，1440×900，无封面占页，标题含“布局校正版” |
| 当前架构图 | DAHV1vt6clw | 8页，A01–A08，与架构文档同编号 |
| 初次导入稿，非当前交付 | DAHV1qh07lg | 保留未删除；部分密集页有裁切，评审请使用校正版 |

查看入口：[原型只读视图](https://www.canva.com/d/9J8wXHyHHiq6Rqx) · [架构图只读视图](https://www.canva.com/d/QUlGweTpF4xr0j9)。访问取决于Canva账号和设计权限；没有额外公开发布或修改分享权限。

## 交付范围

- 黑白灰、克制的桌面工作台；模型操场独立保留，Agent工作台按成员配置多个模型、Skills、MCP。
- 原型覆盖项目、应用创建、编排、成员配置、网页/手机调试、全链路、上下文、记忆、Skills、MCP、决策模型测试、外部接入、测试对比、发布与项目设置。
- 架构图覆盖系统边界、服务分层、多Agent执行、上下文与记忆、可观测链路、逻辑数据关系、Docker部署、生命周期。
- PRD有16个页面需求族与32条编号验收用例；每个页面是代表状态，空态、错误、版本冲突等其余状态用文字定义，不声称已经画完所有弹窗/状态。

## 本地源文件

- [原型HTML](prototype-canva.html)：静态评审画面与Canva导入源，不是交互式应用。
- [架构图HTML](architecture-gallery.html)：可离线打开。
- `diagrams/*.svg`：八张矢量架构图；`diagrams/*.dot`：可修改节点、连线的源文件。Canva中的SVG可能作为图形整体呈现，不能保证每个节点都变成独立编辑控件。
- [架构图渲染脚本](render-diagrams.cjs)：仅用于生成设计图，不接入业务项目。
- [核验与限制](REVIEW.md)。

## 给执行会话的说明

以本目录建设入口和实施修正为最新施工入口；v0.3产品需求与v0.4底座补充为基线，旧目录v0.1/v0.2不用于覆盖本次确认。Python是建议默认路径，不是用户已最终排除Java；由WP-00验证并冻结，不并行建设两套运行时。Jev为候选适配，不是平台必须依赖。

本轮只创建/调整设计文件、验证用截图和Canva设计。没有修改业务源码、数据库结构/数据、启动产品服务或执行发布。仓库中已有其他未提交改动不属于这份设计交付，不能据本稿推断它们的作者或完成状态。
