# studio-mcp

Agent Studio 的独立 Java MCP 集成项目。

## 当前状态

已确定官方 `io.modelcontextprotocol.sdk` 2.1.0，并在 `pom.xml` 锁定直接依赖与构建插件。
**目前只有 Maven 构建配置，还没有 Java 服务入口、鉴权实现或业务测试。**
此前依赖解析成功且显示 `No tests to run`，不能当作服务完成或联调通过。

## 计划中的工程结构

```text
src/main/java/io/agentstudio/mcp/   SDK 适配、受限服务入口、固定目录与调用策略
src/main/resources/               非私密配置与版本化合同制品
src/test/java/io/agentstudio/mcp/  协议、授权、漂移、未知结果测试
docs/                             能力矩阵、证据、启动与回退说明
```

上面的源码目录在实际实现时创建，不用空目录冒充功能。
Java 服务使用官方 SDK，不在平台重新实现 MCP 协议或 Agent ReAct。

## 边界

- 管理身份和工具消费身份隔离；按租户、空间、应用与连接授权。
- 固定目录快照及工具白名单，目录漂移必须显式处理。
- 第一条链路只开放已批准只读工具；未知结果禁止自动重试。
- 不连接或迁移现有业务数据库，不接管 Node/Python Run 写者。
- 不采用 ContextForge，也未为本项目引入 PostgreSQL。
- 不是完整网关产品；OAuth 生命周期、持久审计、管理 API、服务部署均待实现验证。

官方参考：[SDK 2.1.0](https://github.com/modelcontextprotocol/java-sdk/releases/tag/v2.1.0)、
[MIT 许可证](https://github.com/modelcontextprotocol/java-sdk/blob/v2.1.0/LICENSE)。
本地工具位于相邻 `../.local/toolchains/mcp-java/`，不属于本项目源码或发布依赖。
使用上层 `project/` 的统一 Git 仓库和 `studio-v2` 分支，仍独立构建和部署。
