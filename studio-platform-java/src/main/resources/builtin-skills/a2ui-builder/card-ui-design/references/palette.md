# 视觉设计与配色

## 参考图配色如何落地

假设用户需要奶油色背景、墨绿标题、暖橙点缀的经营周报。将浅色铺到摘要区，用墨绿色突出营收和主操作，橙色只标记需要关注的事项。若用户要求蓝灰，则保留面积关系，重选颜色。

示例样式片段，仅对已存在的节点使用。

```json
{"summary":{"background":"#FFF8EB","padding":16,"radius":16,"gap":8},"revenue":{"color":"#124F43","fontSize":30,"fontWeight":700},"attention":{"color":"#983B09","fontWeight":600}}
```

金额要同时交代单位与周期。涨跌用文字或正负号表示。不要只靠红绿，不要从参考图抄业务数字、商标或操作。

## 来源与改编

参考 [anthropics/skills · SKILL.md](https://github.com/anthropics/skills/blob/719bc4d770751e89b8937629f83a2f87bcdef070/skills/frontend-design/SKILL.md) 的方法。此处为 AI Studio 的 A2UI v1.0 卡片重写了规则和示例。上游许可见包内 LICENSE.txt。
