# 2026-12-14 防御性编程与凭据保护

沿用[服务隔离决策](../decisions/0001-backend-boundaries.md)。在[协作入口](../../agent.md)和[规范目录](../../spce/README.md)增加两篇通用规范，并同步到 Java、数据库、API、日志、配置、前端、Python、Git、测试、容器、权限和智能体协作章节。

- [16 防御性编程](../../spce/16-防御性编程规范.md)要求在输入、授权和外部调用边界明确拒绝条件，测试同时核对响应与副作用。参考 OWASP 的[输入校验](https://cheatsheetseries.owasp.org/cheatsheets/Input_Validation_Cheat_Sheet.html)、[出站请求校验](https://cheatsheetseries.owasp.org/cheatsheets/Server_Side_Request_Forgery_Prevention_Cheat_Sheet.html)和[智能体安全](https://cheatsheetseries.owasp.org/cheatsheets/AI_Agent_Security_Cheat_Sheet.html)指南。
- [17 凭据与密钥保护](../../spce/17-凭据与密钥保护规范.md)区分用户密码、平台签发的 API Key 和调用上游所需凭据，明确注入、存储、展示、扫描及泄漏处置要求。参考 OWASP 的[密码存储](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html)、[密钥管理](https://cheatsheetseries.owasp.org/cheatsheets/Secrets_Management_Cheat_Sheet.html)和[日志保护](https://cheatsheetseries.owasp.org/cheatsheets/Logging_Cheat_Sheet.html)指南。

## 验证与范围

- 在 `project/` 核对规范目录、相对链接、标题锚点和 Shell 示例语法。按[测试规范](../../spce/12-测试与质量规范.md)使用本地环境离线运行。部署工具 9 项、观测 5 项、评测 8 项均通过。后两组各有一条 Starlette TestClient 相关的弃用警告。
- [提交与交付检查](../../spce/17-凭据与密钥保护规范.md#提交与交付检查)复用工作区的扫描器和已复核测试样例指纹。扫描器在验证期间有并行更新。更新后运行 `python3 studio-deploy/check_source_secrets.py`，再加 `--include-dist` 检查已有前端产物，两次均返回 0，无规则命中，各跳过 1 个二进制文件。
- 本次只更新规范、协作入口及项目记录。未改动扫描器、Git 钩子、CI、业务接口、数据或运行配置。未重建前端或镜像，未核查 Git 历史、私密配置、真实服务和生产环境。

回退时只撤回本次规范段落、两篇新增规范和对应索引及记录，保留其他并行改动。无需回退数据库、凭据或服务。
