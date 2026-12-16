# 11 Git分支与提交规范

- 开始前确认分支、HEAD 和未提交文件。一个提交只解决一个问题，标题写清模块与改动，例如 `MCP：拒绝目录摘要不匹配的调用`。
- 按文件核对暂存区，禁止覆盖他人改动、提交私密配置或擅自推送。提交和发布分别确认范围。
- 每次提交前完成[凭据检查](17-凭据与密钥保护规范.md#提交与交付检查)。禁止强制加入私密文件。已跟踪文件必须单独核对，新增忽略规则不会清除已提交的内容。
- [本机目录](01-项目工程结构规范.md#本机目录)不设白名单。发现误跟踪时先核对本地副本，再用 `git rm --cached` 仅取消跟踪。涉及凭据时仍须按泄漏流程处理。

**示例**　提交前只读核对。

```sh
git status --short --branch
git diff --check
git diff --cached --check
git diff --cached --stat
python3 -B -m unittest discover -s studio-deploy -p test_repository_layout.py
python3 studio-deploy/check_source_secrets.py
```

**验收**　逐项确认新增、修改和删除，特别检查未跟踪文件与部分暂存的文件。提交说明写明验证结果，记录扫描范围和误报依据。疑似泄漏按[处置流程](17-凭据与密钥保护规范.md#疑似泄漏)处理。

[返回规范目录](README.md)
