# 智能体验卡片与独立首页模板

## 本次边界

- 参数编辑只有“默认 / 自定义”。默认沿用个人及模型配置；旧数据中的 provider-default 省略语义保持兼容，不批量改写历史设置。
- 三套首页外观模板以幂等初始化写入现有 configuration 资源及不可变版本，默认发布。模板只读，可复制为个人首页；已有配置不覆盖。
- 首页无需预先选择应用即可创建、保存、发布。实际发送消息前仍必须选择有权限的已发布智能体；查看外观不调用模型。
- 卡片不绑定智能体或首页。智能体验识别智能体的完整回复，通过 cardId 查找可访问的已发布样式。

## 回复合同

```json
{
  "cardId": "logistics-order card",
  "cardData": {
    "title": "物流信息",
    "nameList": [],
    "test": { "count": 0 }
  }
}
```

卡片配置中设置同名 cardId，字段路径相对 cardData，例如 title、nameList、test.count。不同卡片无需共享内部字段结构。旧卡片未配置 cardId 时使用其资源 UUID。当前账户和空间内不可重复使用同一标识。

支持完整 JSON 对象、最多八个信封的数组，或单个 JSON 代码块；普通文字保持 Markdown。混杂自然语言的片段不猜测解析。未发布或不可访问的标识提示缺失并保留原文，不用示例数据填充，不执行 HTML/JavaScript/表达式。

前端检测后请求 POST /api/studio/experience/runs/:id/cards。后端从当前用户有权访问的运行完成事件读取回复，不相信客户端传来的业务数据或用户 ID。首次完整解析后，样式版本和真实 cardData 保存为该运行的呈现快照；后续发布不影响已生成的呈现快照。尚未解析过的历史运行首次打开时采用当时已发布样式。

权限沿用租户、空间及个人所有权；本次没有额外开放跨用户卡片共享。保留旧首页 cardVersionIds 字段以读取历史数据，但新页面不再编辑或依赖它。

## 验证证据

- 单元/受控接口：45 项通过，涉及参数模式、信封识别、默认模板、首页发布与会话合同、安全字段映射。
- 真实远程测试 MySQL：5 项通过，临时隔离账号与空间；包含初始化并发幂等、无场景首页发布、只读模板、私有复制、cardId 冲突、跨账户拒绝和旧呈现快照保留。测试完成精确清理临时数据。
- 受控浏览器：4 项通过，1440px / 390px；包含两种参数模式、模板直接体验与复制、返回和未保存确认、旧会话、未知提交幂等、实际返回数据映射以及危险文本安全展示。
- pnpm build（含 TypeScript 检查）和本批文件 ESLint 通过。
- 浏览器响应来自受控 fixture；MySQL 中的完成事件也由测试构造。这些不是 Live MCP / 厂商 / AgentScope 执行证据。本批未触发收费模型调用，未部署公网。

截图位于 output/playwright/studio-ui-20260927/screenshots/，测试结果位于 output/vitest/results.json、output/integration/latest/results.json、output/playwright/studio-ui-20260927/results.json（后续运行会更新）。

本机缺少 Python Playwright，浏览器回归使用项目已有 TypeScript Playwright；遵循现有 UI 物料及 frontend-design、webapp-testing 的可操作状态和视觉检查要求。
