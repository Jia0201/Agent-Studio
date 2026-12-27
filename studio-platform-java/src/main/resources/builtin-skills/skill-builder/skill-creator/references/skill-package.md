# Skill 包规范

- name 是简短的能力名称。description 是摘要，说明用途和何时调用。
- 新建时必须包含根目录 SKILL.md。正文用 Markdown 写明触发场景、输入、步骤、输出格式、正常示例和异常处理。文件头由平台生成。
- 补充说明和样例按需放入 references/ 或 assets/，在正文中用相对路径引用。所有文件均提供完整文本。
- Agent 先读 SKILL.md，再根据任务探索包内文件，自行决定是否需要按相对路径请求沙箱运行。不要指定固定执行入口，也不要根据扩展名自动运行。
- 确有需要时可在 scripts/ 提供一个或多个独立的 Python 3 脚本。在 SKILL.md 中逐个说明路径、适用条件、无需运行的情形、预期结果，并用标注 json 的 Markdown 代码块给出输入对象示例。
- 脚本仅用标准库，从全局字典 STUDIO_INPUT 取值，校验字段后用 print 输出简明结果。禁用网络、外部命令、交互输入、环境变量及宿主文件，禁止自行安装依赖。

## 示例与自检

以“计算商品总价”为例，根文档约定输入为整数分和正整数数量。只有两项都有值且需要计算时才请求 scripts/total.py。用户询问价格规则时读取说明即可。

输入示例

```json
{"unit_price_cents": 250, "quantity": 3}
```

脚本示例

```python
import json

price = STUDIO_INPUT.get("unit_price_cents")
count = STUDIO_INPUT.get("quantity")
if type(price) is not int or price < 0 or type(count) is not int or count < 1:
    result = {"error": "请提供非负整数单价和正整数数量"}
else:
    result = {"total_cents": price * count}
print(json.dumps(result, ensure_ascii=False))
```

检查输出字段和单位与正文一致。不要把示例中的商品规则带到其他任务。需要复用的辅助函数保留在当前脚本中，不依赖平台目录或脚本间的隐式状态。
