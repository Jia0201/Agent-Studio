# studio-contracts

Agent Studio 的独立合同项目。当前只实现 G1 第一批 MCP binding JSON Schema 与兼容样例，
不代表运行、身份、发布和 H5 合同已经迁移完成。

```text
schemas/     语言无关 JSON Schema（显式版本）
fixtures/    正反例与边界值，不包含真实业务数据或凭据
test/        JavaScript/Ajv 合同校验
```

运行：Node >=22.12，`npm ci --ignore-scripts`，`npm test`。
依赖锁定在 `package-lock.json`。`npm pack` 可生成合同制品；不直接导入兄弟项目业务源码。
当前 9 项 JavaScript 测试通过；Java 同样例校验和完整合同发布流程尚未实现。

`catalogHash` 在本阶段样例中只校验结构，运行时实际目录哈希和授权子集验证待服务实现。
`approvedReadOnlyTools` 必须由受信控制面批准，不能仅凭上游工具的 `readOnlyHint` 决定权限。
固定配置是部署投影，不引入新的业务配置写入权威。

使用上层 `project/` 的统一 Git 仓库和 `studio-v2` 分支；独立构建及合同制品边界不变，未发布包。
