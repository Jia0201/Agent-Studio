# 2026-12-27 开发与协作入口

沿用仓库根目录的 [agent.md](../../agent.md)。按任务链接 [spce 规范](../../spce/README.md)、[决策记录](../decisions/)和[变更记录](./)，补充从需求、复现到联调和交付的操作步骤。执行职责按[运行网关](../../studio-agent-java/README.md)和[模型网关](../../studio-model-gateway/)划分，避免把所有执行链路都归给官方 AgentScope Service。

- 核对入口的 43 个本地链接及锚点，覆盖 18 份专项规范。`git diff --check -- agent.md` 通过。
- `python3 -B -m unittest discover -s studio-deploy -p test_repository_layout.py` 通过 6 项。`check_business_storage.py` 和 `check_source_secrets.py --include-dist` 均报告 `findings=0`。
- 只调整文档，无接口、数据或部署变更。未运行应用构建、业务联调或容器测试。回退时撤回本次入口改动和本记录即可。
