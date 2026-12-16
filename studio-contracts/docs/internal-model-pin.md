# 固定模型配置 v1

执行服务凭内部服务身份读取已编译的模型配置。浏览器会话无权调用。

- `GET /internal/agent-models/{fingerprint}/pin` 返回与指纹对应的 UTF-8 JSON 原始字节。结构见 `schemas/model-pin.v1.schema.json`，最大 65536 字节。执行服务先核对原始字节的 SHA-256，再解析配置。不能用重新序列化的结果计算摘要。
- `GET /internal/agent-models/{fingerprint}` 保持原有凭据解析接口。仅 `credentialRef=platform-version` 可用。平台重新核对来源主体、部署、厂商和凭据版本。环境变量型引用由执行服务按端点白名单解析。
- 两个请求均只接受已有内部 Bearer 令牌和获准的调用来源。指纹为 64 位小写十六进制，响应均为 `Cache-Control: no-store`。不得在日志记录响应、令牌或凭据。401 表示身份未通过，404 表示未找到，409 表示摘要不符，503 表示服务不可用。发生错误时终止本次解析。
- 平台只从 MySQL 读取固定模型快照。所有执行引擎都通过此接口读取快照。历史文件只能通过离线迁移程序导入，运行服务不读取或写回文件。
