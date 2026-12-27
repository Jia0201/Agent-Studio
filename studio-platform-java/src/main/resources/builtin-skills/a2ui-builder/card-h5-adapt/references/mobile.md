# H5 窄屏与触控适配

## 手机阅读检查

分别以 320、375、430 像素的容器估算，扣除内外边距后再分列。比较一位、七位金额和较长机构名，检查负号、单位、最后一位数字是否还可见。内容放不下时先减少横向并列、调整留白，避免一味缩小字号。

例如订单详情中，让物流状态和预计到达时间先出现，订单号与详细地址换到下方。两个长按钮分别占一行，主要操作用 primary。无需悬停就能辨认操作。日常触控目标以约 44 像素为设计目标，优先使用渲染器原生控件。

这些是设计检查，不声称已在真机测量。不要输出媒体查询、DOM 代码或协议中不存在的宽高属性。

## 来源与改编

参考 [pbakaus/impeccable · reference/adapt.md](https://github.com/pbakaus/impeccable/blob/db524262c0fb5816e768eb54929d5ff7bcd0b143/plugin/skills/impeccable/reference/adapt.md) 的方法。此处为 AI Studio 的 A2UI v1.0 卡片重写了规则和示例。上游许可见包内 LICENSE.txt。
