---
name: order-status-parser
description: 核对已提供的订单 JSON 字段并输出标准记录；用于整理订单查询结果，不发起实际订单查询。
compatibility: Requires Python 3.10+; uses only the standard library; no network access.
metadata:
  author: Agent Studio
  version: "1.0"
---

# 订单结果校验

## 使用条件
已获得授权工具返回的订单记录，需要检查字段完整性并统一输出格式。

## 执行步骤
1. 按 [字段说明](references/FIELDS.md) 核对订单号、状态与来源。
2. 缺少必填字段时停止处理并返回缺失字段，不补造数据。
3. 需要确定性校验时运行 `scripts/parse_order.py`。
4. 参考 [输出模板](assets/response-template.json) 整理结果。

## 本地示例
```bash
python scripts/parse_order.py --input assets/order.example.json
```

## 测试
```bash
python -m unittest discover -s tests
```

## 边界
只处理传入的数据；不调用订单接口，不执行退款或其他业务写操作。
示例文件中的记录为 Mock，不能作为真实订单状态。
