# 协议工作树开发规范

与主工程共用[工程结构和本机目录规则](01-项目工程结构规范.md#本机目录)。本工作树的配置、报告与主工程分别保存。

- **环境配置**　私密配置、工具链、运行状态和恢复副本放入本机 `.local/`，按服务限制访问。清理报告时保留这些文件。
- **测试**　临时脚本和脱敏报告写入 `output/`。HTTP 和 MCP 验证分别使用 `output/runs/http/` 和 `output/runs/mcp/`。可复用脚本和正式测试随源码提交。
- **历史材料**　旧的 `studio-deploy/evidence/` 和 `studio-agent-java/verification/` 仅在本机保留。保留原路径便于查阅旧记录。如需在其他工作区保留旧报告，更新前应先将所需文件复制到仓库外。
- **Git**　根目录与子工程中的 `output/`、`.local/` 均不提交，不用 `git add -f` 绕过。发现误跟踪时先核对副本，再用 `git rm --cached` 取消跟踪。涉及凭据时还应撤销或轮换，取消跟踪不会清除历史提交。

在工作树根目录运行以下检查，无需启动服务或连接数据库。

```sh
python3 -B -m unittest discover -s studio-deploy -p test_repository_layout.py
```
