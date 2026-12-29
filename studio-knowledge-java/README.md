# Agent Studio 知识服务

与评测服务采用相同的 Spring Boot 4 非 Servlet 启动方式，内置 HTTP 监听器。编译目标 Java 17，主类为 [KnowledgeApplication](src/main/java/io/agentstudio/knowledge/bootstrap/KnowledgeApplication.java)。与平台使用[内部接口](../studio-contracts/docs/knowledge-internal-v1.md)通信。

## 独立构建

在仓库根目录执行。生产构建只依赖共享契约和第三方库。

~~~sh
./mvnw -pl studio-knowledge-java -am -Dmaven.test.skip=true package
~~~

测试构建可执行下列命令。带 fixtures 和 tests 后缀的 JAR 只供合同测试使用。

~~~sh
./mvnw -pl studio-knowledge-java -am test
~~~

## 启动与检查

Windows 和 macOS 本地开发可使用[首次安装手册](../studio-deploy/LOCAL_DEV.md#知识库配置)。新配置下运行 `./dev platform` 或 `.\dev.cmd platform` 会同时启动知识服务，自动配置两端连接。已有配置缺少 `knowledge.enabled` 时需自行启用。以下内容适用于独立部署。

在平台和知识服务的私密环境中分别提供同一份专用服务令牌，知识服务还要能通过固定地址访问平台。使用[统一启动器与部署说明](../studio-deploy/BACKENDS.md#知识服务与平台的连接)，本地预览由[预览启动器](../studio-deploy/README.md#知识服务预览)生成私密连接文件。容器通过本模块的 [Dockerfile](Dockerfile) 构建。不要对浏览器或公网代理开放内部端口。

~~~sh
python3 studio-deploy/run_backend.py knowledge --profile development --env-file /run/secrets/knowledge.env -- java -Djava.awt.headless=true -jar studio-knowledge-java/target/studio-knowledge-java-0.1.0.jar
~~~

默认监听 127.0.0.1 的 18119 端口。GET /healthz 和 GET /readyz 只表示进程可以响应。对象存储读写、模型可用性与 ES 权限应通过[图文检索验收](../docs/changes/knowledge-enhanced.md)分别核对。

## 运行约束

- 本服务无自有业务表。身份、幂等收据、文档版本和索引发布使用平台已有的资源事务。无需向本服务发放平台数据库账号。
- 加工线程默认 2 个，队列 32。未完成的请求不自动重放。超时后在文档详情手动重建。
- 文件上限 50 MiB。每份最多 2048 个子片段，每个向量最多 4096 维。进程内缓存可丢弃，命中仍受本次授权快照限制。单库单次查询冷读向量上限 64 MiB，达到上限时结果里会提示未完整召回。
- 模型选择与试搜从平台知识库详情进入。ES 为可选依赖，只在知识服务注入连接和凭据。未接 ES 时可用本地词法和向量索引。
- 参考了 [Dify 分段](https://docs.dify.ai/zh/self-host/use-dify/knowledge/create-knowledge/chunking-and-cleaning-text)、[Elasticsearch 过滤向量检索](https://www.elastic.co/docs/solutions/search/vector/knn) 和 [RRF](https://www.elastic.co/docs/reference/elasticsearch/rest-apis/reciprocal-rank-fusion)。PDF 解析沿用 Apache PDFBox。
