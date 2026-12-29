# 知识服务内部协议 v1

[工作台知识库接口](knowledge-v1.md)由平台鉴权。以下路由只用于平台和知识服务之间，禁止透传浏览器请求头、Cookie、任意 URL 或用户指定的服务身份。

## 平台调用知识服务

固定地址 POST /v1/knowledge/{action}，请求和响应为 JSON 对象。服务身份使用独立 Bearer 令牌。X-Studio-Tenant-Id、X-Studio-Space-Id、X-Studio-User-Id 均由平台根据当前授权身份生成且各出现一次。接收方拒绝重复 JSON 键和重定向。失败只返回 code 字段，错误码使用 KNOWLEDGE_ 前缀。parse 和 preview 的单次请求最多 72 MiB，其他操作最多 3 MiB。

| action | 输入 | 输出 |
|---|---|---|
| settings | 空对象 | workerId 和 elasticConfigured，表示具备配置，不表示连通 |
| parse | name、chunking 及二选一的 content 或 chunks，分别对应原件 Base64 和手动修改后的切片 | chunks、mimeType、terms、postings、normalizedLength，存在父段时另带 parentStarts |
| preview | ticket、name、原件 Base64 编码的 content、chunking、parentChild、batchSize | chunkCount、chunkMode 和前 8 个切片 chunks |
| document | ticket、仅含目标文档的 snapshot | chunks，包含父段、配图占位和当前切片的加工结果 |
| search | ticket、snapshot、mode、limit，query 与 imageDataUrl 仅一项非空，可选 previousQuestion、capture | hits、mode、stages、warnings、timings 等。capture=true 时另带内部字段 _trace，由平台取出用于召回记录 |
| record | month、time、id、baseId、status、source、queryKey、summary、detail | `{"saved":true}` 表示本次召回记录已写入，不保证立即可查 |
| recalls | allowed，以及 month 或成对的 from、to。查详情时使用 month 和 id | items，列表返回摘要密文，详情返回详情密文。分页字段见下文 |
| build | ticket | workerId 标识当前知识服务实例，accepted 表示进入队列。任务结束以平台事务发布的状态为准 |
| remove | base，以及二选一的 generations 或 deleteBase=true。前者按模型、维度和代次清理，后者仅清理指定库的独立索引 | accepted 表示清理请求进入队列。平台删除事务先切断读取 |

snapshot 只含 base 和 files。base 包含 id、tenant 和经裁剪的 profile。files 只列出已经授权的文档，包含 id、revision、version、data 和 index。data 包含切片数、切片参数、手动编辑标记和可选的图片类型。index 只允许本版本的生效代次、模型摘要、维度、向量路数、字节数、ES 和图片描述标记。配置人、模型密钥、对象存储路径和加密正文均不进入快照。

平台的 `KnowledgeClient` 为 preview、document、search、build 注册回调并在 JSON 请求体中写入 `ticket`（小写 UUID）。调用方不能自行指定票据。即使预览不需要调用模型，内部 preview 请求仍须携带票据。预览只允许回调 progress 和用于语义切片的 embed（`segment=true`，每批 1 至 10 段文本），不写入文档或加工任务。

## 召回记录

- **写入。** 平台异步调用 record。`time` 是检索开始时的 Unix 毫秒时间戳，`month` 按 `Asia/Shanghai` 取 `YYYY-MM`。来源 `source` 为 test 或 agent，状态 `status` 为 hit、empty 或 failed。平台按租户和空间生成查询摘要 `queryKey`，分别加密摘要 `summary` 和详情 `detail`。写入失败不改变已取得的检索结果。
- **读取。** 平台把当前可见且符合筛选条件的知识库 ID 放入 `allowed` 数组。知识服务同时按租户、空间和该数组过滤，空数组返回空列表。每项含 `id`、`baseId`、`time` 和 `summary`，按时间和 ID 倒序排列。查详情时改为返回 `detail`，最多一项。只有平台解密并核对记录与授权范围。
- **筛选与分页。** 列表可按 source、status、queryKey 过滤，时间范围包含两个端点。省略 pageSize 时每页最多 20 条，指定 12、24 或 48 时响应带 pageSize，可取得精确计数时另带 total。有下一页时返回 cursor。offset 与 cursor 互斥，offset 必须是 pageSize 的非负整数倍，且两者之和小于 10000。详情不分页。
- **存储。** 两个操作均依赖 Elasticsearch 的 `<前缀>-recall-v1-YYYY-MM` 月索引，未配置时返回 HTTP 503 和 `KNOWLEDGE_ES_NOT_CONFIGURED`。账号需具备[月索引权限](../../studio-deploy/BACKENDS.md)。

## 知识服务回调平台

固定地址 POST /internal/knowledge/{operation}。除服务身份和三个范围头之外还需 X-Studio-Knowledge-Ticket。平台验证来源、票据、范围、动作和期限。票据与当前平台进程绑定。多副本部署需要将回调路由到发出请求的平台实例。同步请求完成即失效，异步任务空闲 30 分钟失效，已领取任务在成功加工后续期，总时长上限 6 小时。平台独立分配回调线程，避免检索占满普通 HTTP 工作线程后无法回调。

| operation | 限定用途 |
|---|---|
| begin | 领取单份任务，核对文件、配置和待发布代次，返回 snapshot 和 generation |
| entries、image、source | 按票据读取当前文档。加工从原始切片开始，检索和阅读只取已发布代次。仅在图像处理中允许读原件 |
| progress | 按代次、配置及文档版本记录阶段与单调递增的进度 |
| checkpoint、restore | 标记已完成的加工阶段或在恢复任务时读取同代次的检查点，见下文 |
| write-picture | 写入当前任务的 JPEG，返回对象序号，单份文件最多 64 张内嵌图 |
| write-features | 只接收 entries。每项包含 documentId、filename、chunk 与对应的 enrichment，原文与模型产物分开。校验文档和连续下标后加密存储 |
| read-vectors、write-vectors | 读取生效版本或写入指定代次的向量块，平台持有对象存储密钥 |
| embed、describe、rerank、generate | 平台复查配置人身份和模型版本，只使用库内已绑定的操作 |
| finish、fail | 比较文档版本、配置版本和代次后发布或记录失败 |

只有已登记的 build 可以写入派生内容。回调不接受客户端指定的存储路径、租户、模型端点或凭据。模型与文件调用不占用数据库写事务。未知结果不自动重试。


## 切片问答与多向量

生成模型每次只收到一个最终切片的标题、文本和可选的本片配图描述。索引服务绑定序号，模型无权改写。摘要、实体、关键词与推演问答保存在同一切片的 enrichment 中。每条问答带 question、answer 和本片连续摘录 evidence，摘录无法定位时丢弃该组。生成内容不写入原文或 Agent 引用。

合并策略每个切片只生成一个向量。多向量策略按正文、可选的摘要、第一条问题和第二条问题分别编码，整路为空时省略。ES 用路号乘 2048 再加原片序号作为定位值。缺少问题的切片不写对应 ES 记录，也不调用空文本向量接口。本地回退保持固定长度，缺位复用原片向量。每个切片按最大余弦相似度参与一次排名。

## 任务检查点

begin 上报 workerId 并领取本次尝试的加工快照与 checkpoint 元数据。checkpoint 保存语义切片 parse、图片理解 vision 或 ES 提交完成标志 index。write-features 和 write-vectors 的成功响应同时确认阶段已提交。恢复时由 restore 读取 parse、vision 或 features，read-vectors 读取本代向量。所有读写仅限票据绑定的文档代次。恢复生成新的 attempt，旧尝试不能继续更新进度或发布结果。停机时 fail 可报告 interrupted。重启后尚未收到该回调的任务由实例标识识别。
