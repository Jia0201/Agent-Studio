# 个人调试会话中的 Python 与文件

## 使用范围

从 Agent 操场进入自己的单 Agent 调试，选择新会话。已获得部署授权的会话在附件旁显示 Python 下拉框。与首页的草稿修改权限分开。普通问答由模型直接回答。查询订单仍走已授权的业务工具，绑定 MCP 的 Agent 不会收到 Python 工具。

| 选择 | 本轮选择了 Python 工具时 |
| --- | --- |
| 按需执行（默认） | 有本轮附件可自动执行，无附件先确认。只开启文件生成也算无附件 |
| 每次确认 | 可展开待执行代码，同意本次或拒绝。拒绝后脚本不能再次请求本轮执行 |
| 最大权限 | 允许在禁网沙箱内自动执行，不获得宿主、额外文件、额外业务身份或联网权限 |

每轮最多一次。模型未选择时不会启动脚本容器。脚本 UTF-8 上限 16 KiB，执行最多 30 秒，标准输出最多 32 KiB。部署策略可收紧时限和输出。脚本仅能读取本轮传入的只读文件，通过 `studio_egress.save_artifact` 返回文件。输入和输出各最多 8 个，单个 1 MiB，合计 2 MiB。文件数据或脚本结果可能进入本轮模型上下文。

## 启用和回退

先按[隔离部署说明](../../studio-deploy/BACKENDS.md#三底座会话隔离)配置脚本节点、文件存储和内部身份。平台和网关使用相同的[受控模式](2026-12-15-execution-isolation.md)，默认为 execution。两端与脚本节点均启用 `STUDIO_SKILL_SANDBOX_ENABLED=true`。在平台 `STUDIO_SKILL_SANDBOX_POLICY_FILE` 中保留已有 `policies`、`approvals`，在同一级新增以下字段。示例中的标识均为占位 UUID。

```json
{
  "pythonGrants": [
    {
      "policyVersionId": "20000000-0000-4000-8000-000000000004",
      "userId": "10000000-0000-4000-8000-000000000003"
    }
  ]
}
```

引用同一文件中已批准、固定镜像和 `network.mode=deny` 的策略 ID。租户与空间来自该策略，每个租户、空间、用户组合最多一项。缺少授权时维持普通会话。更新节点镜像后先上线网关，再加载平台配置，最后发布工作台。只在隔离测试环境使用本机 runc，生产需 runsc。未开通团队、计划、长期记忆、访客或已发布渠道的自主脚本。历史会话不自动升级。

停用时先停止新增授权，核对在途操作，再移除相应的 `pythonGrants` 并重新加载平台配置。旧会话和固定 Skill 记录保留。不重发结果未知的调用，关闭会话不能撤销已派发的操作。没有新增表结构，无需数据库回退。

## 实现与证据

- [协议、审批与预览](../../studio-contracts/docs/agent-python-v1.md)规定 `scriptMode`、临时授权和执行请求。已发布渠道、其他用户和未授权历史会话不能借个人入口申请脚本权限。
- 平台 `ExecutionLinks` 使用已有会话和投递记录限定来源、修订和请求。工作台不可指定脚本内容、镜像或授权标识。待审批源码只从网关按需读取，平台与页面核对票据和实际字节摘要。决定后、过期或取消后不可继续预览。源码不写入审批事件。授权不随切换会话、应用或用户继承。
- 网关 `TurnPython` 按轮提供 `studio_python`，验证模型实际发出的工具调用。平台 `PythonAnalysis` 复查身份、策略、修订、审批与文件，先在已有业务请求表记录操作，再经独立节点单次派发。成功回执加密。脚本不会在平台或网关宿主执行。
- [会话文件](2026-12-15-session-files.md)复用文件服务和下载授权。文件不会因为发送过一次而永久授予脚本读取。

## 复测

在仓库根目录使用项目 JDK、Maven Wrapper 和已安装的 Web 依赖。先构建隔离产物。首条集成命令使用受控模型和模拟节点，无需 Docker。

```sh
./mvnw -pl studio-agent-java -am -Dstudio.build.directory="$PWD/output/runs/agent-python-gateway" package
./mvnw -pl studio-platform-java -am -Dstudio.build.directory="$PWD/output/runs/python-turn/verification" \
  -Dsurefire.failIfNoSpecifiedTests=false -Dtest=AgentPythonContractTest,PythonAnalysisTest,PythonSandboxJobTest,ToolConfirmationsTest,LocalPythonGatewayIT \
  -Dstudio.test.sessionGateway="$PWD/output/runs/agent-python-gateway/studio-agent-java" test
(cd studio-contracts && npm test)
(cd studio-web && pnpm typecheck && pnpm exec vite build --outDir output/runs/agent-python-ui/gateway-dist)
```

真实节点验证须使用已批准、空闲的本机合成数据节点。为上面的平台命令指定 `-Dtest=LocalPythonGatewayIT`，加上 `-Dstudio.test.localSkillNode="$NODE_TEST_CONFIG"` 和 `-Dstudio.test.nodePort="$NODE_TEST_PORT"`。浏览器验证再加 `-Dstudio.test.pythonWeb="$PWD/studio-web"`，使用独立 5597 端口及无头 Chrome，测试结束关闭。两次验证串行，不启动 Docker Desktop。不要把节点配置、脚本原文、凭据或真实用户附件写进测试日志。

2026-12-15 已用合成 CSV（2,3）验证 AgentScope Harness、Pi 和 Google ADK 的四种分支，包括每次确认的同意与拒绝、按需执行和最大权限。真实节点返回文件内容 5。浏览器在 1440×900 下经个人调试接口上传、查看待批源码、同意并下载，核对文件名与字节。浏览器登录、应用展示及编译回执为测试数据，执行使用平台中保存的合成版本、受控模型、H2 与内存对象存储，真实网关与本机 Docker runc。未联调真实模型厂商、云端 MySQL 或 MinIO，未验证生产 gVisor 或变更共享预览。

| 本轮验证 | 结果 | 本地证据（相对仓库根） |
| --- | --- | --- |
| 平台专项、固定 Skill 和渠道回归 | 99 通过，0 跳过。含模拟节点集成。完整专项需传入 `-Dstudio.test.ruff` 指向 Ruff 0.14.3 | `output/runs/python-turn/verified-platform.log` |
| Java 网关与隔离工具 | 47 通过 | `output/runs/agent-python-gateway/package-approval-preview.log` |
| 共享合同 | Java 2 通过，Node 270 通过 | `output/runs/python-turn/verified-platform.log`、`output/runs/python-turn/contracts-final.log` |
| 工作台 | 两份 TypeScript 配置检查、Vite 构建、40 项组件和 10 项受控浏览器测试通过 | `studio-web/output/runs/agent-python-ui/` |
| 实际沙箱 | AgentScope 审批与拒绝、Pi 按需、Google ADK 最大权限，另以浏览器复测 AgentScope 同意分支 | `output/runs/python-turn/verified-node.log`、`output/runs/python-turn/verified-browser.log` |

截图在 `studio-web/output/runs/agent-python-ui/`。其中 `real-approval.png`、`real-result.png` 来自真实节点，权限菜单和窄屏截图来自受控接口。输出目录保留本机验证证据，不随源码一起发布。

## 2026-12-15 追加验证 · 已配置的 GPT

平台通过只读 MySQL 连接校验既有 `gpt-6-astra` 资源版本，重新编译的模型摘要与已有记录一致。使用 OpenAI Responses、AgentScope Harness、隔离的 Java 网关和本机已运行的 Docker 测试节点。全程使用合成数据。以下记录位于本机 `output/runs/python-turn/gpt/`。

| 场景 | 验收结果 | 记录 |
| --- | --- | --- |
| 按需执行 | 提问只要求汇总 3,000 行 CSV 并保存文件。模型选择了 `studio_python`，无确认弹窗，返回值及下载文件均为 145178144，与独立复算一致 | `auto.safe` |
| 每次确认 | 校验源码与审批摘要、拒绝其他用户查看和下载、重复提交不产生第二次运行。127、315、28 合计 470 | `second.safe` |
| Chrome 1440×900 | 页面上传 CSV，预览 450 字符的模型生成脚本，点击同意并下载。118、94、270、59 合计 541，文件内容为 3 字节的 541 | `chrome-script.safe` |
| 订单查询对照 | 没有附件、已验证客户身份或订单工具。模型说明限制，工具调用及结果均为 0。未访问真实订单 | `order.safe` |

浏览器截图及文件在 `studio-web/output/runs/agent-python-ui/gpt/`，分别为 `approval.png`、`result.png`、`sum.txt`。首次接口检查因测试输入本身含有检测源码泄漏的关键词而中断。首次浏览器只要求小数据求和，已显示 416 及生成文件，但没有看到脚本审批，未计作脚本验证。更换数据、明确要求 Python 后完成上述确认用例。

测试进程只使用已有模型授权。测试会话在 H2，文件在内存对象存储。浏览器沿用测试登录、应用展示数据及编译回执。未验证共享预览、正式登录、MinIO 持久化、已授权订单 MCP 或生产部署。其他运行底座和最大权限模式沿用前面的受控测试结论。
