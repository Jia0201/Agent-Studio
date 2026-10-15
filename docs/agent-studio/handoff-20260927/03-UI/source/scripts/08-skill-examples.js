
const SP_EXAMPLES = [
  {
    "id": "python-order",
    "name": "order-status-parser",
    "label": "Python · 订单结果校验",
    "desc": "SKILL.md、Python 脚本、参考文档、JSON 资源和 tests 自定义目录。",
    "icon": "code",
    "files": {
      "SKILL.md": "---\nname: order-status-parser\ndescription: 核对已提供的订单 JSON 字段并输出标准记录；用于整理订单查询结果，不发起实际订单查询。\ncompatibility: Requires Python 3.10+; uses only the standard library; no network access.\nmetadata:\n  author: Agent Studio\n  version: \"1.0\"\n---\n\n# 订单结果校验\n\n## 使用条件\n已获得授权工具返回的订单记录，需要检查字段完整性并统一输出格式。\n\n## 执行步骤\n1. 按 [字段说明](references/FIELDS.md) 核对订单号、状态与来源。\n2. 缺少必填字段时停止处理并返回缺失字段，不补造数据。\n3. 需要确定性校验时运行 `scripts/parse_order.py`。\n4. 参考 [输出模板](assets/response-template.json) 整理结果。\n\n## 本地示例\n```bash\npython scripts/parse_order.py --input assets/order.example.json\n```\n\n## 测试\n```bash\npython -m unittest discover -s tests\n```\n\n## 边界\n只处理传入的数据；不调用订单接口，不执行退款或其他业务写操作。\n示例文件中的记录为 Mock，不能作为真实订单状态。\n",
      "scripts/parse_order.py": "#!/usr/bin/env python3\n\"\"\"Validate a local order record. No network requests or business writes.\"\"\"\nfrom __future__ import annotations\n\nimport argparse\nimport json\nimport sys\nfrom pathlib import Path\nfrom typing import Any\n\n\ndef parse_order(payload: dict[str, Any]) -> dict[str, Any]:\n    if not isinstance(payload, dict):\n        raise ValueError(\"Input must be a JSON object\")\n    required = (\"order_id\", \"status\", \"source\")\n    missing = [key for key in required if not isinstance(payload.get(key), str) or not payload[key].strip()]\n    if missing:\n        raise ValueError(\"Missing required fields: \" + \", \".join(missing))\n    return {\n        \"order_id\": str(payload[\"order_id\"]),\n        \"status\": str(payload[\"status\"]),\n        \"source\": str(payload[\"source\"]),\n        \"updated_at\": payload.get(\"updated_at\"),\n        \"mock\": bool(payload.get(\"mock\", False)),\n    }\n\n\ndef main() -> int:\n    parser = argparse.ArgumentParser(description=__doc__)\n    parser.add_argument(\"--input\", type=Path, required=True)\n    args = parser.parse_args()\n    try:\n        payload = json.loads(args.input.read_text(encoding=\"utf-8\"))\n        print(json.dumps(parse_order(payload), ensure_ascii=False, indent=2))\n        return 0\n    except (OSError, ValueError, TypeError) as exc:\n        print(json.dumps({\"error\": str(exc)}, ensure_ascii=False), file=sys.stderr)\n        return 1\n\n\nif __name__ == \"__main__\":\n    raise SystemExit(main())\n",
      "references/FIELDS.md": "# 字段说明\n\n| 字段 | 类型 | 必填 | 含义 |\n| --- | --- | --- | --- |\n| order_id | string | 是 | 已授权的订单标识 |\n| status | string | 是 | 来源返回的原始状态，不自行推断 |\n| source | string | 是 | 数据来源 |\n| updated_at | string / null | 否 | 来源提供的更新时间 |\n| mock | boolean | 否 | 是否为模拟数据 |\n\n缺失字段应返回错误；不得根据时间、描述或金额自行生成状态。\n",
      "assets/order.example.json": "{\n  \"mock\": true,\n  \"order_id\": \"MOCK-1001\",\n  \"status\": \"运输中\",\n  \"source\": \"订单服务 · Mock\",\n  \"updated_at\": \"2026-09-27 10:20:00\"\n}\n",
      "assets/response-template.json": "{\n  \"order_id\": \"<来自输入>\",\n  \"status\": \"<来自输入>\",\n  \"source\": \"<来自输入>\",\n  \"updated_at\": null,\n  \"mock\": true\n}\n",
      "tests/test_parse_order.py": "\"\"\"Local unit tests. Run: python -m unittest discover -s tests\"\"\"\nimport importlib.util\nimport unittest\nfrom pathlib import Path\n\nsource = Path(__file__).resolve().parents[1] / \"scripts\" / \"parse_order.py\"\nspec = importlib.util.spec_from_file_location(\"parse_order\", source)\nmodule = importlib.util.module_from_spec(spec)\nspec.loader.exec_module(module)\n\n\nclass TestOrderParser(unittest.TestCase):\n    def test_valid_record(self):\n        result = module.parse_order({\"order_id\": \"MOCK-1001\", \"status\": \"运输中\", \"source\": \"Mock\"})\n        self.assertEqual(result[\"order_id\"], \"MOCK-1001\")\n\n    def test_missing_source(self):\n        with self.assertRaises(ValueError):\n            module.parse_order({\"order_id\": \"MOCK-1001\", \"status\": \"运输中\"})\n\n    def test_reject_list(self):\n        with self.assertRaises(ValueError):\n            module.parse_order([])\n\n\nif __name__ == \"__main__\":\n    unittest.main()\n"
    },
    "directories": [
      "scripts",
      "references",
      "assets",
      "tests"
    ]
  },
  {
    "id": "reference",
    "name": "answer-with-evidence",
    "label": "文档 · 有据回答",
    "desc": "仅使用说明与参考文档，不包含脚本；可作为最小文档型示例。",
    "icon": "book",
    "files": {
      "SKILL.md": "---\nname: answer-with-evidence\ndescription: 根据已提供的证据回答业务问题；用于需要保留引用、区分事实与不确定性的回答场景。\n---\n\n# 有据回答\n\n## 执行规则\n1. 阅读 [引用规则](references/CITATIONS.md)。\n2. 只使用已提供的证据；无法确认时直接说明。\n3. 输出结论、证据与未确认项，不生成虚假引用。\n\n## 输出格式\n结论 → 依据 → 未确认信息。\n",
      "references/CITATIONS.md": "# 引用规则\n\n引用必须指向已提供的来源；不把猜测或模板占位当作证据。\n\n缺少来源时标记“来源未提供”，不编造链接。\n"
    },
    "directories": [
      "references"
    ]
  },
  {
    "id": "standard",
    "name": "standard-skill",
    "label": "标准目录 · 空白模板",
    "desc": "包含 SKILL.md 与三个可选空目录，可继续添加任意文件或目录。",
    "icon": "folder",
    "files": {
      "SKILL.md": "---\nname: standard-skill\ndescription: 在这里填写这个 Skill 能完成的具体任务，以及应当使用它的情境。\n---\n\n# Skill 指令\n\n## 使用条件\n填写适用任务和必要输入。\n\n## 执行步骤\n填写步骤；需要代码时引用 scripts/ 下的具体脚本。\n\n## 输出要求\n填写输出格式与完成条件。\n\n## 错误处理\n输入缺失或执行失败时应返回明确原因。\n"
    },
    "directories": [
      "scripts",
      "references",
      "assets"
    ]
  }
];

