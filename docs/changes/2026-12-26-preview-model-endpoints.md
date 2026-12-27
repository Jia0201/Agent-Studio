# 本机预览的模型端点授权

本机代理可能将模型域名解析到保留地址。旧预览启动器只给执行端追加 DeepSeek 授权，平台内的[模型网关](2026-12-26-model-gateway.md)实际连接厂商时仍会拒绝该地址。

## 授权范围

- [平台启动器](../../studio-deploy/local_stack.py)与[执行端](../../studio-deploy/preview_runtime.py)共用 [preview_model_endpoints](../../studio-deploy/preview_environment.py) 生成 `STUDIO_MODEL_ALLOWED_ENDPOINTS`。缺少本机授权文件时，不增加 DeepSeek 例外。
- 授权来自 `.local/v2-runtime/deepseek-chat.endpoint`，内容仅允许 `https://api.deepseek.com/chat/completions`。文件仅存此地址，不存模型密钥。文件必须属于启动用户、仅属主可访问，使用常规文件、单一链接且不超过 128 字节。启动器拒绝符号链接、权限不安全的文件和自定义地址。
- 旧数据面沿用原本的本地测试地址及可选 OpenAI Responses 授权。其他预览进程、生产配置与 Java 端点匹配规则不变。

## 生效和回退

启动时读取授权，运行中的进程不会热更新。已有执行端加载授权、仅平台遗漏时，待在途请求结束后按原有预览配置重启 `platform`。如果新建或撤销授权文件，需同步重启 `runtime` 和 `platform`。先确认待启动的构建产物与目标版本一致。回退时撤销本机授权，必要时恢复旧版启动脚本，再验证两端的准入结果。无需数据库迁移。

## 验证

在 `studio-deploy` 执行 `python3 -B -m unittest test_backend_profiles test_preview_environment test_source_secrets test_local_stack test_preview_runtime test_repository_layout`。使用临时目录和合成身份检查两端授权一致、撤销、拒绝地址替换与异常文件、数据面隔离。73 项通过。该测试不启动共享预览或调用外部模型。

## 百炼中国内地公共模型列表

本机代理会将百炼域名解析到网关默认拒绝的保留地址。模型管理的查询和导入复核都由平台执行。启动器仅向本机 `platform` 的 `STUDIO_MODEL_ALLOWED_ENDPOINTS` 追加经过验证的目录地址，不改变执行端、生产来源策略或网关的 DNS 检查。

本机可选文件 `.local/v2-runtime/qwen-public-cn-models.endpoint` 仅允许写入 `https://dashscope.aliyuncs.com/compatible-mode/v1/models`，不含密钥。文件校验和 DeepSeek 相同。缺少文件时不追加地址。新建或撤销该文件后只需重启本机 `platform`。回退时撤销该文件并重启同一组件。

向量和重排使用独立的本机端点文件。同一目录下的 `qwen-public-cn-embedding.endpoint`、`qwen-public-cn-multimodal-embedding.endpoint` 和 `qwen-public-cn-rerank.endpoint` 分别对应文本向量、多模态向量和重排。各文件仅接受 [preview_environment.py](../../studio-deploy/preview_environment.py) 中同名的固定 HTTPS 地址，使用与目录文件一致的权限检查。只配置目录文件不会开启推理地址。

执行 `python3 -B -m unittest test_preview_runtime test_preview_environment test_local_stack`，47 项通过。使用本机平台包的 `ProviderTargets` 对同一目录做无密钥验证，旧配置在 DNS 检查阶段失败，追加配置后收到 HTTP 401。原包仅重启本机 `platform` 后，通过 `GatewayInterceptor.SHARED` 和运行中的网关再次确认目录返回 HTTP 401。此结果仅证明能连到厂商，未验证账户授权后的模型清单。
