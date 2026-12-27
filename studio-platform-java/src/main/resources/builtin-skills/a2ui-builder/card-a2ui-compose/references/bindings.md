# A2UI 结构与交互配置

## 从字段到动作

样例数据中有 order.id，订单号由 Text 展示，用户希望查看订单详情。保留嵌套路径，单独放按钮文字。以下是组件片段，只有白名单包含相应组件时才可采用。

```json
[{"id":"number","component":"Text","text":{"@path":"/order/id"}},{"id":"detailsLabel","component":"Text","text":"查看订单"},{"id":"details","component":"Button","child":"detailsLabel","variant":"primary","action":{"event":{"name":"viewOrder","userMessage":"查看订单","context":{"id":{"@path":"/order/id"}}}}}]
```

父容器引用 number 和 details，detailsLabel 仅作为按钮子节点。事件只传必要字段。若用户只要求展示，省略按钮。不要添加虚构的服务地址或宣称已执行操作。

## 来源与改编

参考 [a2ui-project/a2ui · SKILL.md](https://github.com/a2ui-project/a2ui/blob/dcc9f1820f6daacb2b8cd78ef2aa630c7f517651/skills/a2ui/SKILL.md) 的方法。此处为 AI Studio 的 A2UI v1.0 卡片重写了规则和示例。上游许可见包内 LICENSE.txt。
