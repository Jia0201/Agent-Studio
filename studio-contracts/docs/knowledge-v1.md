# 工作台知识库 v1

[请求、绑定及来源定义](../schemas/knowledge.v1.schema.json) · [跨语言样例](../fixtures/knowledge-v1.json) · [模型单轮上下文](model-knowledge.md)

## 身份和变更

根路径为 `/api/knowledge-bases`。所有接口沿用工作台登录会话。服务端从当前用户的工作空间核对租户与成员资格。租户内成员可以查看、检索、下载和挂载。维护文档和删除知识库要求当前处于创建空间，且是创建者或该空间管理员。客户端不能指定租户、工作空间或用户。

变更和检索 POST 遵循工作台的 Origin 和 `X-Studio-Request` 约束。除原件二进制上传外，请求体使用 JSON。新建、上传、脚本分析及 DELETE 还需 `Idempotency-Key`，值为客户端生成的小写 UUID。一次操作沿用同一键。同键修改内容返回 409。分析若返回执行结果未知，不得换键自动重试。

| 方法 | 相对路径 | 输入与输出 |
|---|---|---|
| GET | 根路径 | `items` 为知识库摘要列表，`sandboxEnabled` 表示运行环境已配置，`scripts` 只含本人获批的脚本 id、revision 和 name |
| POST | 根路径 | `create`，返回知识库摘要。名称在本租户内唯一 |
| GET | `/{base}` | `base` 和 `documents` 文档摘要列表 |
| POST | `/{base}/documents` | 每次一个文件，原件上限 50 MiB，返回文档摘要。支持二进制和 JSON 两种传输方式 |
| GET | `/{base}/documents/{doc}` | `document` 和 `chunks`，每个片段有原文、序号、标题、页码和行号 |
| GET | `/{base}/documents/{doc}/original` | 附件下载，保持原始文件字节 |
| POST | `/{base}/search` | `search`，返回 `mode`、`tookMs` 和 `hits`。默认 hybrid、5 条，最多 20 条。auto 等价于 hybrid，text 只走词法检索 |
| POST | `/{base}/documents/{doc}/analyze` | `analyze`，脚本固定至指定 revision。返回 `operationId` 和纯文本 `output` |
| DELETE | `/{base}/documents/{doc}` 或 `/{base}` | `{"deleted":true}`。删除知识库同时停用其文档 |

知识库摘要包含 `id,revision,name,description,visibility,canManage,documentCount,updatedAt`。文档摘要包含 `id,revision,name,folder,size,chunkCount,updatedAt`。版本为十进制字符串，时间为 Unix 毫秒，大小为字节。知识库的更新时间取创建和现存文档中最新的时间。

## 文件上传

单文件最多 52,428,800 字节，超出时返回 413。工作台使用 `application/octet-stream`，请求体直接传原始文件。`X-Knowledge-Name` 必填，`X-Knowledge-Folder` 为空时可省略。两个头分别使用 `encodeURIComponent` 编码，服务端解码后按 `uploadMetadata` 校验。目录为相对路径，不接受空段、隐藏路径、反斜线及目录跳转。

兼容原 `application/json` 的 `upload` 请求，标准 Base64 最长 69,905,068 个字符，解码后仍检查文件字节数。若网关配置请求体上限，二进制上传至少需要 50 MiB，兼容 JSON 时应预留 67 MiB。两种传输使用相同的文件名、目录和文件摘要核对幂等键。文档解压、正文和索引容量独立校验。

## 检索与来源

例如，发送 `{"query":"AX-700 能退货吗","mode":"hybrid","limit":3}`。命中条目带 `baseId,documentId,name,revision,chunk` 和以下信息。

- `exact` 表示规范化查询在文件名、标题或正文完整出现。
- `lexicalRank,bm25` 为词法名次与 BM25 分值，`characterRank,similarity` 为相邻字符覆盖路线的名次与相似度。0 名表示该路无候选。
- `score` 是按排名融合的相对排序值，不能直接解释成答案正确率。混合时对两路的 `61 / (60 + rank)` 取均值，缺席项贡献 0。

入口成员可选 `knowledgeBindings`，按库保存 `id` 和 `revision`，最多 8 个。运行时检索当前有效文档。引用返回受服务器校验的 `citation`，文档版本与库版本独立。片段 `index` 从 0 起，行号从 1 起且含首尾。PDF 按页内抽取行号定位，其他格式的 page 为 0。标题和抽取行可能与排版不同，下载原件可核对。查看时重新鉴权。

## 沙箱输入

请求包含 `skillId,revision,startIndex,count,question`。一次选取同一文档连续 1 至 10 个片段，问题允许空串。沿用 [脚本审批与隔离](../../docs/changes/2026-12-15-session-sandbox.md)，不接收临时代码或文件路径。脚本通过 `STUDIO_INPUT` 读取 `name,revision,question,chunks`。示例可放入按既有流程发布和审批的 Python Skill。

```python
import json

needle = STUDIO_INPUT["question"].strip()
matches = [
    {"index": part["index"], "page": part["page"], "count": part["text"].count(needle)}
    for part in STUDIO_INPUT["chunks"]
    if needle and needle in part["text"]
]
print(json.dumps(matches, ensure_ascii=False))
```

脚本只能看到所选片段和上述元数据。当前策略要求断网，不随请求下发数据库、对象地址、整库或会话附件。未启用或未授权时拒绝执行。
