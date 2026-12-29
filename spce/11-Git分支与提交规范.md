# 11 Git分支与提交规范

## 1. 分支策略与并行协作

- 动手前先执行 `git status --short --branch` 与 `git log -n 5 --oneline`，确认当前分支、HEAD 及工作区中是否存在他人并行修改。
- 推荐按任务类型切分短生命周期分支（如 `feat/<模块-主题>`、`fix/<模块-问题>`、`refactor/<模块-主题>`），避免在主分支直接堆积未验证改动。
- 多人或多会话并行修改同一仓库时，严禁覆盖、格式化或 `git reset`/`git checkout` 他人未提交的文件；遇同一文件冲突先对比差异并与负责人对齐。
- 本地提交、合并分支与推送远端分步确认，未经明确确认禁止强推（`git push --force`）或改写已共享历史。

## 2. 提交粒度与提交说明

- 坚持原子提交：**一个提交只解决一个明确问题**，避免将重构、功能开发与无关格式化混在同一个提交中。
- 提交标题清晰标明范围与改动结果，支持以下两种规范格式之一：
  - 中文模块前缀：`<模块>：<动作与具体结果>`（如 `MCP：拒绝目录摘要不匹配的调用`）
  - Conventional Commits：`<type>(<scope>): <简明摘要>`（`type` 取 `feat`、`fix`、`refactor`、`perf`、`test`、`docs`、`chore`）
- 涉及重要变更的提交正文须简要说明：改动原因、影响模块、实际执行的测试/构建验证结果，以及是否存在跳过项或风险说明。

## 3. 暂存区与忽略边界

- 禁止盲目执行 `git add .` 或 `git add -A`；必须按文件路径核对 `git diff --cached` 后逐项暂存。
- 严禁强制加入（`git add -f`）私密配置文件、构建产物或本机目录；[本机目录](01-项目工程结构规范.md#本机目录)（`.local/`、`output/`）不设例外白名单。
- 新增 `.gitignore` 规则不会自动清除已被 Git 跟踪的历史文件；发现误跟踪时先确认本地副本安全，再用 `git rm --cached <path>` 仅取消跟踪。若涉及凭据，须立即执行[疑似泄漏流程](17-凭据与密钥保护规范.md#疑似泄漏)。

## 4. 提交前必检命令与验收

**示例**　提交前只读核对清单：

```sh
git status --short --branch
git diff --check
git diff --cached --check
git diff --cached --stat
python3 -B -m unittest discover -s studio-deploy -p test_repository_layout.py
python3 studio-deploy/check_source_secrets.py
python3 studio-deploy/check_source_secrets.py --staged
```

**验收**　逐项确认暂存区的新增、修改和删除列表，排查未跟踪文件与部分暂存差异；确认布局检查通过且凭据扫描 `findings=0`；提交说明完整记录验证范围与结果。

[返回规范目录](README.md)
