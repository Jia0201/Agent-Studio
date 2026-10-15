# 给其他Agent的开工指令

**当前已在开发，不要重新从零启动：优先复制 [AgentScope底座纠偏修改令](../implementation/AGENTSCOPE-CORE-CORRECTION.md) §8。** 下面模板作为原建设范围参考；当前任务是接通真实运行，不是重复创建一轮文档/骨架。

先开一个集成会话，再按合同拆分专项会话。本文件不自动创建任务或启动执行。

## A. 总集成Agent：先复制这一段

工作目录选择 `/Users/ahs/project/Agents/AI-Studio/studio`。

```text
开始增量建设 Agent Studio，不重建现有项目。你负责 WP-00 总集成与合同冻结，先完成G0，再按工作包推进后续实现，不要一次无边界地改完整仓库。

最新执行覆盖：先读仓库 docs/agent-studio/implementation/AGENTSCOPE-CORE-CORRECTION.md，接续当前实现按R0～R5施工；不要以安装依赖/仅admit接口代替AgentScope正式运行，也不要改成替换整个控制面。

唯一开工入口：
/Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/IMPLEMENTATION-ENTRY.md

按入口阅读 IMPLEMENTATION-CORRECTIONS.md、WORK-PACKAGES.md、FOUNDATION.md、METADATA.md、PRD.md 和 TRACEABILITY.md。修正文档优先于旧的草稿/发布、事件游标、资产设计，不能直接照旧METADATA建表。

现有React/Vite + Fastify + Node Worker保留；AgentScope做执行底座；按Python建议路径完成验证并锁定版本，不另起Java实现。复用现有MySQL、Redis、MinIO；项目沿用workspace；模型操场保留；不新增商业多租户或审批中心。

先读取仓库指令、git status及现有实现，保留所有未提交改动，不reset/覆盖。当前设计目录在git仓库外，安排受版本控制的交接副本与共享基线，保证后续worktree能读取；不要把别人的修改无差别打包提交。

解决：调试也有不可变版本和模型绑定；Agent专用归档及幂等身份；每Run提交有序事件；持久执行身份、epoch fencing和副作用账本；模型/记忆的真实AgentScope适配接口。

第一批交付是：现状清单、具体依赖版本与验证证据、物理数据设计、TS/Python共用fixture、内部API/事件/执行状态机、迁移计划、配置部署合同、文件所有者和任务依赖表。按修正文档G0清单验收。局部验证可用显式Mock，真实调用受凭据/预算约束。

不得未经明确环境和授权执行生产迁移、公开部署、客户写工具或消耗未知预算。缺条件列BLOCKED，同时继续其他安全工作。

报告区分：已存在、已实现未验证、Mock通过、Live通过、部署通过、未执行、阻塞。G0没通过不宣称底座完成或可部署。阶段结束给变更文件、测试证据、未决项和下一批应分配的WP编号。
```

## B. 专项Agent：替换WP编号后发送

```text
你只负责 WP-XX，仓库 /Users/ahs/project/Agents/AI-Studio/studio。

先读 /Users/ahs/project/Agents/AI-Studio/design/agent-studio-v0.3-20260921/IMPLEMENTATION-ENTRY.md、IMPLEMENTATION-CORRECTIONS.md、WORK-PACKAGES.md 中对应包及引用需求。

确认集成负责人已经交付的合同版本和前置依赖。若未冻结，不自造接口、表、事件；可做只读盘点、fixture或独立骨架并报告依赖。以工作包产物和验收为完成标准。

开始前检查git status和路径所有权，保留已有修改；不改其他包实现。共享入口、依赖/锁文件、迁移journal交集成人协调，不整体重写后端或另建基础设施。

需要实现而不只是画页面/写TODO；执行数据迁移、真实付费调用和部署前确认环境及授权。Mock不冒充Live；没执行测试不能写PASS。

交付：文件用途、合同版本、运行方法、配置/迁移影响、测试命令与结果、证据、限制、下一包接入说明。合同冲突给复现和最小建议，不私自建第二套协议。
```

| 分配方向 | 编号 |
|---|---|
| 数据库字段、约束与迁移 | WP-01 |
| MinIO资产、权限、引用删除及归档恢复 | WP-02 |
| Node后端、调度与可靠状态 | WP-03 |
| Python AgentScope、多Agent、模型调用 | WP-04 |
| Skills管理/脚本与MCP接入 | WP-05 |
| 上下文、记忆与检查点 | WP-06 |
| React页面、模型操场与手机预览 | WP-07 |
| 调用链路、事件查询、SSE、统计 | WP-08 |
| 测试集、发布、状态与回滚 | WP-09 |
| 外部Agent调用与增强监控 | WP-10 |
| Docker、运维与部署演练 | WP-11 |
| 系统验收、故障注入、业务演示 | WP-12 |

## C. UI设计进行中时补充这一段

```text
当前先负责WP-07的React组件与页面结构。采用简洁中性色，不使用大面积AI蓝/紫渐变。原型只用于内容对应，不当最终UI。

用V01～V16和FR/AC矩阵保留需求，包含空态/错误/加载/版本冲突。后端未就绪可以显式fixture开发，但不混入真实运行列表，不生成假运行步骤。

保留模型操场，统一头部与横向筛选工具栏。手机是同一对话的预览，不创建第二次模型调用。修改已有未提交的入口/全局样式前协调文件所有者。
```

## D. 统一结果格式

```text
工作包 / 源码版本 / 合同版本：
完成范围：
实际变更文件：
迁移与配置影响（是否实际执行）：
测试：命令、环境、PASS/FAIL/BLOCKED/NOT RUN、证据位置：
Mock与Live各自结果：
未完成项/风险：
需要其他包提供的输入：
下一步及交接入口：
```

生产目标、发布授权和真实客户凭据不能从本模板推断，需在对应执行会话明确。
