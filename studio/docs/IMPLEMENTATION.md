# AI Studio V1 实施记录

依据：2026-09-08 交接包与用户最新指令。业务目录初始为空，根目录不是 Git 仓库；未推送、未创建 PR。

按 M0 工程与环境、M1 数据及认证、M2 配置与调用、M3 双模型和调试、M4 多模态、M5 用量和恢复、M6 回归推进。运行时固定采用 React/Vite、Fastify、Drizzle/mysql2/MySQL、Redis/BullMQ 和独立 Worker。

用户后续明确要求直接连接其服务器，不使用 Docker，也不安装本地 MySQL/Redis。开发库为用户指定 studio，Redis DB 选择授权范围 5–10 内的独立命名空间；禁止清空共享服务。远程连接方式先核验，独立测试库仍须明确授权。真实厂商调用尚未授权，Live 用例受阻。本地 Mock 只模拟厂商协议，不代替 MySQL/Redis 或真实厂商验收。

采用已安装的 frontend-design、security-best-practices 和 playwright Skills；中文、黑白灰、32px 控件、非模态调试分栏和持久化 TypeScript 测试以用户要求为准。Context7 只查询公开库使用方式。

开发与测试使用私密文件中分别指定的 MySQL 数据库、Redis DB 和项目前缀。真实地址、端口、账号、库名及 DB 编号不写入代码或文档。仅获得明确授权的开发／测试配置可启用 `ALLOW_REMOTE_PLAINTEXT`，生产环境继续拒绝。未安装本地数据库，也未创建 Docker 容器。

用户新增 MinIO：S3 API HTTP 32809、控制台 32810、私有 studio 桶，授权本轮 test 内部账号前缀真实闭环。正式资产已切换到 MinIO StorageService，原 artifacts 增量扩展，business_sessions 明确业务归属；本地仅临时缓存与旧数据保留。具体 Key／上海日期／鉴权代理／Range／恢复／迁移审批见 STORAGE.md，新增 14 项不替换原 80 项。

只读旧资产核对：测试环境 4 条旧本地记录、文件齐全且 SHA-256 匹配，其中 2 张早期 Mock PNG 完整解码失败；开发环境 0 条旧本地记录。未修改或迁移它们，证据 output/storage/legacy-inventory-*.json。新 fixture 已替换为实际生成可解码 PNG，并新增损坏图像拒绝测试。旧清单迁移需先获用户确认，损坏条目单独处理。

开发回归已发现并修复：MySQL 时间戳自动更新精度导致部分迁移、空审计 detail、取消锁顺序、驱动与服务器会话 UTC 不一致、跨账号幂等重放、跨 SSE 分片密钥回显、未知视频提交状态、归档前 URL 失效恢复、上传与删除竞态。全部失败尝试保留，最终结果以验收报告为准。

2026-09-12 公共厂商配置增量：静态公共目录改为只增不改的初始化种子，运行时目录读取数据库最新已发布版本。模型配置页默认仅展示当前账户连接，公共厂商通过独立弹窗选择；保存以单一事务创建当前用户的连接、加密凭据、公共模型版本绑定和配置快照，不访问厂商、不产生生成调用。`providers`、`credentials`、`deployments`、`provider_imports` 增加可空个人所有者；新记录强制绑定登录用户，归属不明的旧记录不向普通成员开放。公共模型能力和受管路由在 UI 与写接口均只读。

同轮模型请求故障确认根因是开发／测试 API 与 Worker 并行占满远程 MySQL 连接。已将连接池上限收敛为环境变量控制（默认 1），并仅在厂商请求开始前为 Worker 数据库认领增加有限重试；进入提交阶段后继续禁止盲目重发收费请求。
