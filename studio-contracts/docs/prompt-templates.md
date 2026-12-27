# 工作台提示词模板

提示词按当前租户和工作空间共享。新建和编辑只传名称、描述和正文。所有选择器使用同一目录。

| 请求 | 约定 |
| --- | --- |
| GET /api/prompt-templates | 支持 search、sort、limit、cursor。旧的 category、operation 不再过滤结果。 |
| POST /api/prompt-templates | name 必填，最多 120 字。description 可选，最多 500 字。content 必填，UTF-8 最多 50 KB。 |
| GET /api/prompt-templates/{id} | 返回正文、currentVersion 和当前用户的 canEdit。 |
| PATCH /api/prompt-templates/{id} | 提交修改的内容和 expectedVersion，版本冲突时保留本地编辑。 |
| GET /api/prompt-templates/{id}/versions | 按版本倒序返回历史正文，复制历史版本不修改当前版本。 |
| DELETE /api/prompt-templates/{id} | 当前空间的所有有效成员均可删除共享模板，独立于 canEdit。删除后全空间目录同步移除，保留历史版本、运行快照和操作审计。跨空间访问或重复删除返回 404。 |

新模板按原文保存，双花括号按普通文本处理。旧模板的变量有默认值时仅替换一次，缺失值时保留原占位符。旧客户端显式传入的变量沿用名称、类型和长度检查。模型调用只有在最终输入与版本渲染结果一致时才引用该版本，追加或手动修改后按实际输入提交。服务端仍校验空间、版本及文本一致性。

对应[请求结构](../schemas/legacy-prompt.schema.json)和[跨端样例](../fixtures/legacy-resource-inputs.json)。
