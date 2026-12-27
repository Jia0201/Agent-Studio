# 信息布局与数据配比

## 分栏示例

门店对比要求左侧本周收入占 62%，右侧显示复购率。用 split，leftPercent 设为 62。让标题、数据行和操作区在外层 Column 依次出现。下面是数据行的组件片段，补全引用后再输出。

```json
[{"id":"stats","component":"Row","children":["incomeCol","returnCol"]},{"id":"incomeCol","component":"Column","weight":62,"children":["incomeLabel","income"]},{"id":"returnCol","component":"Column","weight":38,"children":["returnLabel","returnRate"]}]
```

收入增长 62% 属于数据，保持其绑定。多个长字段可竖排。只有请求明确或图像结构确需分栏时才分栏。

## 来源与改编

参考 [pbakaus/impeccable · reference/layout.md](https://github.com/pbakaus/impeccable/blob/db524262c0fb5816e768eb54929d5ff7bcd0b143/plugin/skills/impeccable/reference/layout.md) 的方法。此处为 AI Studio 的 A2UI v1.0 卡片重写了规则和示例。上游许可见包内 LICENSE.txt。
