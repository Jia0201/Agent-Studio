# 三底座在线会话隔离与脚本审批

## 调试和部署

| 模式 | Docker 需求 | 执行位置 |
| --- | --- | --- |
| [默认 execution](2026-12-15-execution-isolation.md) | 只有脚本节点需要 Docker | 三个底座在网关进程内运行，按需调用脚本容器 |
| 显式 off | 会话沙箱不要求 Docker | 保持现有 AgentScope Service、Pi、Google ADK 路径。禁止脚本在宿主执行 |
| required，本机测试 | 本机 Docker Desktop | 仅开发和测试回环地址允许显式启用 runc |
| required，生产 | 独立 Linux 节点的 Docker 和 gVisor | 节点只接受已批准的 digest 和 runsc。普通开发机无需运行 Docker |

开关作用于整套平台和运行网关进程，不能由浏览器或对话自行更改。两者必须一致设置 `STUDIO_SESSION_SANDBOX_MODE`。隔离模式下的底座、所有者、租户、空间及修订按会话固定。已有会话不跨模式迁移。不同执行模式可以用独立环境分别调试。[部署接线](../../studio-deploy/BACKENDS.md#三底座会话隔离)与[节点运维](../../studio-sandbox/OPERATIONS.md)说明各服务身份、镜像构建和配置方式。

## 生命周期和权限

下文描述 required 模式下的会话与固定 Skill 包。个人对话按需编写的 Python 有[独立授权和一次性审批](2026-12-15-agent-python.md)，无法借用固定包审批。

1. 平台负责登录、版本绑定、保存会话索引、投递回执及脚本审批。内部网关按控制与事件两套身份鉴权。注册、文件发布、会话操作均核对服务端所有者。隔离请求使用独立路径，节点不可用、登录范围不符或底座改变时拒绝。未获批准的能力不会改由普通服务执行。
2. 创建会话先检查节点，首条消息创建独立的无网络 Java 工作容器。AgentScope 使用官方 Harness 2.0.5，Pi 和 Google ADK 使用原生引擎。多轮保留同一进程。网关复用现有模型版本解析、访问控制、MCP 目录校验和指令 Skill 读取逻辑。每次模型请求重新解析固定版本。工作容器只经标准输入输出提交模型消息、工具名称与参数，不能选择上游地址或认证信息。工具请求必须匹配当前轮已批准的调用，参数不可替换。重复授权、过期会话、脚本结果未知均不重放。
3. 脚本须保存并经部署审批固定用户、包哈希、入口、策略版本及镜像。平台核对会话和资源绑定，复用业务请求表去重并加密成功回执。仅限本人单 Agent 的获批 Python 包，禁网。开启本轮[文件权限](2026-12-15-session-files.md)后可处理只读附件并主动返回文件。每次执行单独启动只读挂载冻结包的容器，结束销毁。取消会话可阻止后续派发，已提交的操作仍可能完成。
4. 主动关闭使用 `DELETE /v2/sessions/{id}`，先取消在途运行。失败和取消回收工作容器，回收状态未确认时报告错误。节点最多同时维护 8 个会话和 1 个脚本任务，等待模型或工具上限 300 秒，轮次间空闲上限 1800 秒。网关和节点使用内存记录，需固定同一实例，重启后不恢复会话。节点过期回收不等同于删除平台审计记录。
5. 当前不支持固定团队、长期记忆、需额外执行策略的计划和预算、宿主工具或交互审批型工具。关闭隔离也不会在宿主执行已发布脚本。兼容引擎标识保留原版本，实际会话以 `runner` 和 `isolation` 回执核对。

契约见[网关](../../studio-contracts/docs/isolated-gateway-v1.md)、[会话帧](../../studio-contracts/docs/session-sandbox-v1.md)、[脚本](../../studio-contracts/docs/skill-sandbox-execute-v1.md)。无需新增业务表。审批应通过受控部署文件更新，脚本内容、入口或策略变更后重新审批。

## 验证

常规回归包含 Maven 的 `-Psession-probe -pl studio-sandbox/session-worker,studio-platform-java -am verify`、合同的 `npm test`、节点的 pytest 和 Ruff、部署 unittest、Web 测试与独立构建。以下手动用例仅用于单独授权的本机测试节点。工作目录为 project，`BUILD_ROOT` 为对应 Maven 隔离构建根的绝对路径，`NODE_ENV_FILE` 为测试节点私有配置，`RUFF_BIN` 为固定版本可执行文件。

```sh
./mvnw -pl studio-platform-java -am -Dtest=LocalSkillNodeIT \
  -Dsurefire.failIfNoSpecifiedTests=false -Dstudio.build.directory="${BUILD_ROOT:?}" \
  -Dstudio.test.localSkillNode="${NODE_ENV_FILE:?}" -Dstudio.test.ruff="${RUFF_BIN:?}" \
  -Dstudio.test.sessionGateway="$BUILD_ROOT/studio-agent-java" test

studio-sandbox/.venv/bin/python -B studio-sandbox/tests/manual_gateway_docker.py \
  --local-docker --build "$BUILD_ROOT/studio-agent-java" \
  --node-env "$NODE_ENV_FILE" --node-port 8092 --scripts
```

- 第一组使用 H2、内存包归档和回环模型。经过真实平台工作区、审批、发布、冻结、会话创建、独立网关、容器脚本、运行结果投影和关闭。去掉 sessionGateway 参数可单独检查平台派发和加密回执。
- 第二组使用合成模型、MCP、凭据及审批端点，经过真实独立网关和两个镜像。三底座分别检查两轮历史、一次 MCP、一次脚本、跨用户和跨底座拒绝、销毁后查询失败。
- 本机实测使用 Docker Desktop runc。生产上线前须在真实 Linux/runsc 验证准入、会话文件分离、进程和网络限制、资源耗尽、撤销、取消和异常回收。在真实数据库、对象存储、模型和 MCP 上完成最小权限端到端测试，并核对工作台及各发布渠道。独立服务联调不会切换已有共享预览。

## 回退

停止新建和派发，等待或取消在途任务，按所有者关闭会话，核对节点容器和脚本请求回执。平台、网关和节点同步关闭脚本开关。若允许恢复普通模式，移除本机测试开关，将平台和网关一起切回 off，恢复原控制面及数据面配置和构建版本，重新创建会话。强制隔离环境回退应保持停止接收请求，直到上一个合规版本通过预检。禁止把失败会话或未知投递转送至宿主。
