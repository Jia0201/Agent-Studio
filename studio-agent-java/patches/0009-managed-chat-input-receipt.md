# Managed Chat 的入站事件回执

适用于 AgentScope Java 2.0.5，按 [components.lock.json](../components.lock.json) 的顺序在 0001 至 0008 之后应用 [0009](0009-managed-chat-input-receipt.patch)。只需要重新构建控制面 `aistiod`。应用和构建步骤见 [2.0.5 构建说明](../../docs/changes/2026-12-13-agentscope-2.0.5.md)。

## 接口

向 `POST /api/v1/chats/{chatId}/turns` 发送消息时，控制面仍先检查聊天归属、资源授权、会话与绑定，在原会话锁内调用数据面。数据面成功应答且只返回同一运行会话的一条 `user.message` 时，控制面在原有 HTTP 202 响应中增加以下可选字段。

| 字段 | 类型 | 来源 |
| --- | --- | --- |
| `inputEventSeq` | 十进制字符串 | 数据面 `SessionEventDto.seq`，要求为正数，保留 64 位精度 |
| `inputEventId` | 字符串 | 同一条事件的 `id`，缺失或空白时省略 |

数据面回执的正文、凭据与其他事件字段均不返回。使用控制面事件流核对输入时，按同一运行会话的 `metadata.managedSeq` 与 `metadata.managedEventId` 对应，控制面自己的事件序号独立计数。

## 缺失回执

成功应答的事件数组缺失、无法解析、超过 2 MiB、事件数量异常、类型不符、会话不匹配或序号无效时，沿用原有 HTTP 202 响应，不增加回执字段。数据面会话已删除时返回的 `seq = -1` 也属于此情形。客户端应将输入归属保留为未知，避免自动重发或根据时间、文本猜测对应的运行。原有 HTTP 409 忙碌重试和超时处理保持不变。

## 验证与回退

在已应用补丁的 `agentscope-service/aistio` 下执行。测试用临时回环 HTTP 服务验证身份头、忙碌重试、超时及有无回执的响应。

```sh
GOMAXPROCS=1 CGO_ENABLED=0 go test -p=1 -mod=readonly -count=1 \
  -run '^(TestStudioManagedInput.*|TestStudioWake.*|TestPostSessionWakeEventRetriesLeaseReleaseRace)$' ./internal/product
```

切换前等待在途请求结束，保留原控制面程序及配置。回退时恢复原程序，使用同一存储、身份配置与端口重启控制面，核验健康检查与已有登录状态。旧版本响应会缺少这两个字段。补丁不修改表结构或历史数据。
