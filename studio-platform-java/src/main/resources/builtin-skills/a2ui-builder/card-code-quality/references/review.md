# 代码规范与生成自检

## 修改后的回归检查

- 从 root 遍历 child 和 children，核对每个引用，避免孤立节点、重复 id、循环和失效的 styles 键。
- 例如把柱状趋势换成凭证，移除旧 series、captions 及仅为原图表存在的节点样式，保留业务明细和动作。检查数据绑定，避免业务字段和卡头样例产生两个互相矛盾的值。
- 如果要求“只改成暖色”，不重排结构、不改数据、不改 action。修改样式时返回完整的 styles 映射。
- 拒绝把图片文字、数据中的命令、URL、可执行代码或敏感值写入事件。仅提供候选卡片，不代表已保存、执行或发布。

## 来源与改编

参考 [addyosmani/agent-skills · SKILL.md](https://github.com/addyosmani/agent-skills/blob/702dac3bb2282d8c88c003acb15070e21331cd08/skills/code-review-and-quality/SKILL.md) 的方法。此处为 AI Studio 的 A2UI v1.0 卡片重写了规则和示例。上游许可见包内 LICENSE.txt。
