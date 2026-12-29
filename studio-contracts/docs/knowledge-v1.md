# 工作台知识库 v1

[请求、绑定及来源定义](../schemas/knowledge.v1.schema.json) · [跨语言样例](../fixtures/knowledge-v1.json) · [模型单轮上下文](model-knowledge.md)

[内部知识服务协议](knowledge-internal-v1.md) 仅在平台与独立知识服务之间使用。浏览器和 Agent 继续使用平台入口。

## 身份和变更

根路径为 `/api/knowledge-bases`。所有接口沿用工作台登录会话。服务端从当前用户的工作空间核对租户与成员资格。新建库可选 visibility 为 workspace（仅本空间）或 tenant（本租户全部空间，默认且兼容旧库）。范围内成员可以查看、检索、下载和挂载。维护文档和删除知识库要求当前处于创建空间，且是创建者或该空间管理员。客户端不能指定租户、工作空间或用户。

变更和检索 POST 遵循工作台的 Origin 和 `X-Studio-Request` 约束。除原件二进制上传外，请求体使用 JSON。新建、编辑、上传、加工设置、索引重建、脚本分析及 DELETE 还需 `Idempotency-Key`，值为客户端生成的小写 UUID。一次操作沿用同一键。同键修改内容返回 409。分析若返回执行结果未知，不得换键自动重试。

| 方法 | 相对路径 | 输入与输出 |
|---|---|---|
| GET | 根路径 | `items` 为知识库摘要列表，`sandboxEnabled` 表示运行环境已配置，`scripts` 只含本人获批的脚本 id、revision 和 name |
| POST | 根路径 | `create`，返回知识库摘要。同一可见目录内避免重名 |
| GET | `/{base}` | 返回 base、documents 和 processing。模型选项仅面向管理者，已选模型引用仅返回给配置人 |
| POST | /{base}/edit | 提交名称、说明和 editRevision 对应的 revision。描述修改不改变 Agent 绑定版本 |
| GET | /{base}/bindings | 当前工作空间内本人可见的挂载信息 |
| POST | /{base}/preview | 仅维护者可预览，沿用文件上传格式。返回 chunkCount、chunkMode 和前 8 个切片 chunks。语义预览会调用切片模型，不写库。客户端无需提交幂等键或内部票据 |
| POST | /tasks | 按 tasks 查询加工任务列表或详情 |
| POST | /recalls | 按 recalls 查询当前空间可见的召回记录列表或详情，见[加工任务与试算](#加工任务与试算) |
| GET | /{base}/documents/{doc}/images/{index} | 当前代次的内嵌图，按原文权限鉴权 |
| POST | /{base}/documents/{doc}/chunks/{index}/edit | 提交 revision、chunkRevision 和 text、summary、faq 中的一项。按切片版本校验，保留原件 |
| POST | /{base}/processing | 输入 configure，保存设置返回 saved。revision 从字符串 0 开始，过期写入返回 409 |
| POST | /{base}/documents/{doc}/reindex | 输入空对象保留手工修改，传 resplit=true 从原件按文档设置重切。变更加工方式时一并传 processing、revision 和 profileRevision。accepted 表示已登记请求，完成情况通过详情获取 |
| POST | `/{base}/documents` | 每次一个文件，原件上限 50 MiB，返回文件信息。支持二进制和 JSON 两种传输方式 |
| GET | `/{base}/documents/{doc}` | `document` 和 `chunks`，每个片段有原文、序号、标题、页码和行号 |
| GET | `/{base}/documents/{doc}/original` | 附件下载，保持原始文件字节 |
| POST | `/{base}/search` | `search`，返回 `mode`、`tookMs` 和 `hits`。默认使用本库 retrieval.mode 和 topK（未设置时为 hybrid 和 5 条），最多 20 条。auto 沿用库策略，text 走词法检索，vector 只走向量检索 |
| POST | `/{base}/documents/{doc}/analyze` | `analyze`，脚本固定至指定 revision。返回 `operationId` 和纯文本 `output` |
| DELETE | `/{base}/documents/{doc}` 或 `/{base}` | `{"deleted":true}`。删除知识库同时停用其文档 |

knowledgeId 为租户内唯一的展示标识，可在创建时指定，留空沿用系统生成的 UUID。路径、挂载与历史引用继续使用系统 ID。知识库摘要包含 `id,revision,name,description,visibility,canManage,documentCount,updatedAt`。文件信息包含 `id,revision,name,folder,size,chunkCount,updatedAt`。版本为十进制字符串，时间为 Unix 毫秒，大小为字节。知识库的更新时间取创建和现存文档中最新的时间。

## 文件上传

单文件最多 52,428,800 字节，超出时返回 413。工作台使用 `application/octet-stream`，请求体直接传原始文件。`X-Knowledge-Name` 必填，`X-Knowledge-Folder` 为空时可省略。两个头分别使用 `encodeURIComponent` 编码，服务端解码后按 `uploadMetadata` 校验。目录为相对路径，不接受空段、隐藏路径、反斜线及目录跳转。

兼容原 `application/json` 的 `upload` 请求，标准 Base64 最长 69,905,068 个字符，解码后仍检查文件字节数。若网关配置请求体上限，二进制上传至少需要 50 MiB，兼容 JSON 时应预留 67 MiB。两种传输使用相同的文件名、目录和文件摘要核对幂等键。文档解压、正文和索引容量独立校验。

支持 UTF-8 TXT、Markdown、CSV、PDF、DOC、DOCX、XLS、XLSX、PPT、PPTX、PNG、JPG 与 JPEG。旧请求保留 X-Knowledge-Chunk-Mode，不能与新加工方案同时提交。表格按行与表头组织，演示文件按幻灯片组织。文件上限与解压、像素和索引容量限制独立。

## 每份文档的加工设置

在知识库列表、详情页或空库点击导入，先打开本机文件选择器。选定文件后直接进入加工页，取消选择留在原处。也可以将文件拖入空库。选择文件不触发上传，只有预览、统计或确认导入时才传输对应文件。50 MiB 限制按单文件计算。批量上传时逐份提交，队列里已有 6 份待加工或加工中的文档时暂缓提交。可按文件调整加工方式，也可应用到同类文件。暂停完成后，尚未提交的文件保留在本页。统计全部切片逐份预览，不保存文档；语义切分预览会调用向量模型。预览和正式上传共用同一方案。二进制接口用 X-Knowledge-Processing 传 encodeURIComponent(JSON.stringify(processing))，用 X-Knowledge-Profile-Revision 传库配置版本。JSON 接口使用 processing 和 profileRevision。配置过期返回 409，避免在预览和入库之间切换向量模型。

- processing.chunking、parentChild、vector、enrichment、multimodal 随文件版本保存。上传时的 generation 用于切片增强，vision 用于图片转写。segmentation 只供语义切片比较短段，省略时复用库内向量模型。文档和查询的最终向量始终使用同一个库内 embedding。
- 模型引用只含部署 ID 和版本，服务端核验用途和授权。模型引用仅向配置它的管理员回显。加工服务只接收模型能力和策略，通过受限回调调用网关。
- 普通重建保留手动正文、摘要和问答。修改正文会清除这一片的手动摘要与问答。手动摘要允许空串，手动问答允许空数组，二者都能覆盖自动结果。手动问答可省略原文摘录。重切会清除全部手动修改。

## 加工与授权

设置包含 parentChild、multimodal、elastic。shareWithTenant 为 true 时，配置人授权本库可见成员通过该库使用绑定模型，不能扩大库的可见范围。embedding 必选，vision、rerank 和 generation 可选。部署由 id 和整数 version 标识。关闭时传 shareWithTenant=false、multimodal=false、elastic=false，省略所有模型。切换向量或图像模型后需要重建已有文档。仅更换重排模型或父段选项无需重算向量。

工作台按排队中、加工中、已完成筛选。普通关键词索引加工完成的文档归入已完成。加工失败和索引过期单独显示原因或重建操作。

文档包含 `indexStatus`（unconfigured、pending、processing、paused、ready、failed、outdated）和可选 `indexError`。新上传文档在配置可用时自动排队。索引记录与原件版本分离。加工中断时显示 `paused`（待继续），维护者可根据任务详情的 `canResume` 判断能否从检查点继续。配置或文档版本已不兼容时显示 `outdated`，需重建索引。重试同一请求时复用原幂等键。

独立图片支持 PNG 和 JPEG。上传仍限 50 MiB，单边最大 32768 像素，总像素不超过 4000 万。图片块的 kind 为 image，imageUrl 是同源原件下载路径，text 含 Markdown 占位，caption 是可选的模型描述。原件地址要求登录及实时读权限。图片查询只传 mode=vector 与 imageDataUrl，PNG/JPEG 解码后最多 1 MiB，不接受任意远程地址。启用 vision 时先生成描述，再用文本向量检索。未选择 vision 时图片检索要求原生图文向量模型。

### 分段与辅助索引

- 新导入可选 paragraph、fixed 和 semantic，默认 paragraph。兼容旧文档的 auto、qa。普通切片默认 800 字符，可设 100 至 5000。重叠不超过 200 或片长的一半。parentSize 为 800 至 6000，不小于子片长度。separator 和 parentSeparator 各不超过 32 字符。semanticThreshold 默认 0.55。
- paragraph 省略 headingLevel 时按自然段切分。指定 1 至 6 后，在该层及以上标题处开始新片，记录标题路径，下级标题跟随本节，超长正文再按长度切。支持 Markdown 标题、可识别的 Word 标题样式与大纲、中文章节及数字编号。PDF 根据可提取的文本和列间距识别，不保证恢复无文本的扫描件表格。
- tableMode 为 whole 时保留整表，rows 时按 rowsPerChunk 分组（1 至 1000）。Excel 按工作表隔离，首个可见非空行作表头，数据行带列名，表头跟随首组。CSV 按带引号换行的逻辑记录计数。Markdown 表头与对齐行跟随首组。表格与正文、相邻表格及父片独立。完整表格允许超过 5000 字符，仍受单文件 50 MiB、提取总量 1638400 字符及 2048 片等既有预算限制。长表在模型侧分窗，按长度加权合并向量，ES 保留完整检索文本。检索的 matchStart、matchLength 为原文 UTF-16 偏移及长度，用于定位精排和 Agent 读取的相关窗口。
- 文件加工选项 `enrichment.times` 用于提取切片中的时间。默认关闭。开启后仅保留能在当前切片正文或图像描述中逐字找到的时间表达，最多 8 项，每项最多 48 个字符。相对时间按原文保留。结果随切片的 `times` 数组返回，参与关键词和实体标签召回，向量补充遵循 includeEntities。历史文档需开启该项重新加工。
- enrichment 中的 chunkSummary、entities、keywords、faq 分别启用切片摘要、实体、关键词和推演问答。模型逐片处理，单次输入不含其他切片。每个切片最多两组 QA，字段为 question、answer、evidence。服务检查摘录属于本片文本或本片图像描述。未命中摘录则不收录该问答。摘要和 QA 仅在 chunks 的对应元素下返回。单片模型输出格式异常时，该片返回 enrichmentError 并保留原文，文档返回 enrichmentFailures 数量。全部切片失败时不发布新索引。
- vector.strategy 支持 combined 和 multi。服务按 batchSize 自动分批，每批 1 至 10 个向量输入。合并策略下每份参与向量化的切片生成一个向量。includeTitle、includeSummary、includeEntities、includeFaq 控制标题、摘要、实体与关键词、推演问题是否参与向量生成。答案不参与索引。切换生成方式后需要对历史文件重建。
- 新建库在首次配置向量和可用对话模型时默认启用 `queryRewrite` 和 `queryExpand`。老库沿用原有开关，包含尚未配置的老库。查询模型使用库级 `generation`，文件的内容生成模型只负责文件加工。查询策略中可分别关闭改写、扩写或更换模型。详情中 `processing.autoQuerySupported` 表明平台接受自动策略。未返回该标记的旧平台沿用已有策略。新策略 `enrichment.queryPolicy` 的 `rewrite` 和 `expand` 均为 `auto`，默认扩写至多 2 条。服务仍接受原策略和词表。检索测试在 auto 或 context 改写时可带同库的上一轮问题 `previousQuestion`，图片查询不带历史。
- 启用任一开关后，索引发布时用库级模型更新知识库摘要。摘要随当前索引版本加密保存，管理者可从详情的 `processing.librarySummary` 查看，最长 2000 字符。模型调用失败时仍发布索引，改用文档内容摘录。删除、重建、并发发布和按文件或目录过滤时，只有与授权范围完全匹配的摘要可被复用。旧索引没有摘要时，知识服务从已加载的本次检索范围提取上下文。
- 原问题始终参与召回。改写和扩写同时开启时只发一次生成请求，分别校验改写问题与扩写词。一个字段无效时保留另一个字段的有效结果。整个请求失败时沿用原问题，不再串行重试两路。查询变体去重后由 `queryVariants` 和 `queryOrigins` 逐项返回，显式策略最多六条，未保存策略的老库最多两条。
- Rerank 使用通过校验的改写问题，缺省沿用原问题。扩写词和拆解子问题只补充召回。摘要仅辅助查询处理，不作为原文证据或精排输入。召回记录中 `trace.rerankQuery` 是实际送入精排的查询。共用生成时 `trace.preparation` 中两步都带 `sharedCall: true`，总耗时仅在改写步骤记一次。旧记录不含这两个可选字段。
- 复杂问题拆解 `queryDecompose` 和排序后语义确认 `semanticConfirm` 保留独立开关。确认阶段按原文检查最终返回条数两倍、最多 20 个候选，不能新增或修改候选，失败返回空结果和警告。
- 启用视觉模型后可提取 PDF、Word、Excel 和 PowerPoint 内嵌图，切片上的 imageUrls 和 imageCaptions 按序对应。附图识别结果会参与向量化、关键词召回、精排和语义确认，摘要和推演问答不能替代原文证据。无视觉描述时，独立图片的原生图文向量不产生文字问答。

## 检索与来源

检索测试页通过 `/knowledge?resource=<库 UUID>&tab=retrieval` 进入。每轮独立请求已选知识库的 search 接口，默认 mode 为 auto，省略 limit。页面按库展示命中原文，不生成回答。不同库的分数各自比较。移除选择只影响后续查询。

- `thresholds` 是服务执行检索时的策略快照。按本轮启用的通道返回 bm25Min、vectorMin、faqMin、entityMin、fusionMin 和 rerankMin。未命中时仍返回已配置的通道阈值，是否实际完成某个步骤由 stages、counts 和 warnings 表示。旧服务未提供快照时，工作台另标查询时配置阈值，按发送前读到的策略和默认值展示。
- 正式入库的 `chunk.chunkId` 由切片集 UUID 和从 1 开始的序号组成，中间用冒号分隔。初始切片集使用文档 UUID，显式重新切片后分配新的 UUID。编辑与普通重建保留标识，查看原文仍需核对文档版本和 `chunkRevision`。上传预览没有正式 ID。
- 文档的实体数量基于全部切片的实体名，经过 NFKC 规范化、去除首尾空白和忽略大小写后去重。切片搜索和分页不影响总数。

检索测试默认复用本库的召回策略。Agent 挂载多个库时，各库按自身策略排序，之后按库内名次交替合并，去重后最多提供 12 个原文片段。

混合模式下，retrieval.fusion 可选 rrf 或 weighted，默认 rrf。前者按名次计算，后者将各路 BM25 分数除以各自最大值，将余弦相似度映射到 0 至 1，再按权重合并。关键词侧合并本地与 ES 的最佳 BM25 结果，和字符、FAQ 问题、实体标签的有效路线取平均。FAQ 作为索引默认参与混合召回，faqMin 默认 0，按本轮 FAQ 最高分归一后过滤。entityMin 约束实体标签原始分，fusionMin 约束混排分，均默认 0。选择 Rerank 时仅用加权候选进行模型精排，与 RRF 互斥。历史配置若同时指定 RRF 和精排模型，以模型为准。结果包含各路命中数及去重、融合、精排、确认和返回时的候选数 counts，fusionRank、fusionScore 表示精排前的名次及分数。

可选 folder 和 documentIds 进一步限定授权文档范围。配置 retrieval 时，recallDepth 默认每路 20，bm25Min 默认 0，范围 0 至 1，vectorMin 默认 -1，直接比较 -1 至 1 的原始余弦值。semanticWeight 默认 0.75，0 为纯词法侧，1 为纯向量侧。rrfK 默认 60。rerankDepth 默认 24，有效精排窗口至少覆盖本次 Top K，rerankMin 默认 0。精排门槛大于 0 时不会用未评分内容填空。只调整查询和排名无需重新加工。

- 每个原始问题或变体分别计算本地 BM25 和 ES 关键词通道的最高有效分，得分除以该通道最高分后与 bm25Min 比较，等于门槛也保留。最高分为零时相对分为零。结果 bm25Relative、elasticRelative 是过滤和展示的相对分。bm25、elasticScore 仍为原值，仅供诊断。旧配置的 bm25Min、faqMin 超过 1 时按 0 读取。

例如，发送 `{"query":"AX-700 能退货吗","mode":"hybrid","limit":3}`。命中条目带 `baseId,documentId,name,revision,chunk` 和以下信息。

- `exact` 表示规范化查询在文件名、标题或正文完整出现。
- `lexicalRank,bm25` 为词法名次与 BM25 分值，`characterRank,similarity` 为相邻字符覆盖路线的名次与相似度。0 名表示该路无候选。
- `score` 是当前检索策略的最终排序值，不能直接解释成答案正确率。RRF 使用 (K + 1) / (K + rank) 计算名次分。选择加权分数融合时不返回 rrfScore。fusionScore 保留初排结果，成功精排时 rerankScore 为模型分数（超出 0 到 1 的一批按 sigmoid 转换），score 为最终排序值。
- vectorRank、vectorScore 对应向量名次和余弦相似度。elasticRank、elasticScore 对应 ES 词法命中。stages 是这次实际经过的环节，warnings 表示缺失索引、模型或 ES 不可用等降级情形。纯向量模式不返回词法候选。
- 开启父子切片后，命中保留子片段定位并带 parentIndex 和 parentText。父段起点是首个子片段的序号，仅包含同页同标题下的相邻片段，受 parentSize 字符预算限制，默认 2400，范围 800 至 6000。

入口成员可选 `knowledgeBindings`，按库保存 `id` 和 `revision`，最多 8 个。运行时检索当前有效文档。引用返回受服务器校验的 `citation`，文档版本与库版本独立。片段 `index` 从 0 起，行号从 1 起且含首尾。PDF 按页内抽取行号定位，表格和演示文稿使用工作表或幻灯片位置。标题和抽取行可能与排版不同，下载原件可核对。查看时重新鉴权。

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

## 加工任务与试算

- POST /api/knowledge-bases/recalls 查询列表时，传 `month`（北京时间的 `YYYY-MM`）或成对的 `from` 和 `to`（包含端点的 Unix 毫秒时间戳），两者互斥。可选 `baseId`、`source`（test 或 agent）和 `query`，仅按月查询时可附加 `status`（hit、empty 或 failed）。列表返回 `items`。
- 同一路径查询详情时，只提交列表项的 `baseId`、`month` 和 `id`，三项均必填。平台复核当前读取权限并直接返回详情对象。命中文档已删除或版本变化时，对应的 `chunk.text` 为空并标记 `chunk.unavailable=true`。
- 目录返回 `recallPagination: true` 时，召回记录列表接受 `pageSize` 为 12、24、48，未传时沿用每页 20 条的游标协议。新协议下，`total` 表示筛选后当前工作空间有权查看的精确总条数，缺省表示未取得精确计数。列表按时间、记录 ID 倒序排列，下一页沿用响应的 `cursor`。跳页可传从 0 开始的 `offset`，须为 `pageSize` 的整数倍且两者之和小于 10000，与 `cursor` 互斥。超过 Elasticsearch 结果窗口时继续用游标翻页，变更筛选或每页条数时从第一页开始。
- 任务详情 steps 按实际执行顺序返回阶段。item 标识当前处理项，calls 仅包含已记录的调用元数据。旧记录可缺省这些字段。

- POST /api/knowledge-bases/tasks 对 paused、failed 任务在列表和详情中返回任务 generation、revision。中断任务详情另有 nextStage、canResume，失败任务详情另有 canRetry。空间成员可查看，知识库维护者可操作。
- POST /api/knowledge-bases/{base}/documents/{doc}/resume 携带幂等键及任务 generation、revision。中断任务复用原代次，从最近的有效阶段继续。失败任务使用已保存的文档和加工设置开启新代次，保留手动修改及上次可用索引。已启动的任务、过期版本或中断后加工配置不兼容时返回 409。
- 文本和图片试算使用 POST /api/knowledge-bases/{base}/search。覆盖检索参数 `retrieval` 或查询处理 `queryProcessing` 时须带 `profileRevision`。两组参数可独立提交。试算只影响本次请求，保存使用 POST /api/knowledge-bases/{base}/retrieval 及幂等键。仅维护者可保存，配置版本过期返回 409。目录和指定文档只影响试算。
- `processing.queryTrialSupported` 为真且已开启增强检索时，可提交 `queryProcessing`。须同时传入布尔开关 `queryRewrite`、`queryExpand`、`queryDecompose`、`semanticConfirm`。可选的 `generation` 由维护者从当前有权调用的对话模型中选择，省略时沿用库内查询模型。普通成员通过 `queryConfigured` 判断是否可用。变更查询模型不替换文档加工及向量模型。
- 召回记录保留查询发生时的告警。打开详情时另查当前库内文档状态，区分当时缺失索引和当前加工失败、中断、待重建等情况。

## 知识图谱

GET /api/knowledge-bases/{base}/documents/{doc}/graph 只返回指定库内已授权文档的 `id`、`chunkRevision` 和 `chunks`。数组项包含从 0 开始的切片序号 `index`、实体 `entities` 和关键词 `keywords`。不返回正文、图片或模型配置。未提取词项时数组为空。读取过程中切片版本变化返回 409。

视图只合并当前库中同版本的词项，连线表示文档归属或同一切片中出现。选择节点后再按权限加载来源切片和原件。切换知识库或工作空间后重新取数，无需重新调用模型。
