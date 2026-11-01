# 新版实施覆盖账本

状态：**PARTIAL，未全量交付**。本表不把路由、Mock或原型测试计为生产完成。

基准：28页、147功能、264动作、62验收项；原型 SHA-256：`f9918224d32b3afda0c3916136188e7eaa22e704abbae626bba2017290269749`。

## 页面与剩余范围

页面 | 代码状态 | 未完成/待验证
--- | --- | ---
P00 | PARTIAL | 手工创建/编辑已接接口；需求理解生成、附件解析、多轮自动修订、共享Skill副本未完成，不能把手工创建当成AI生成。
P01 | PARTIAL | 当前仅当前账户已发布应用；尚无跨账户显式分享授权、全库分页。真实发布调用等待集成环境。
P02 | PARTIAL | 当前仅当前账户已发布应用；尚无跨账户显式分享授权、全库分页。真实发布调用等待集成环境。
P03 | PRESERVED | 保留原五模态/参数/资产业务；本批未完成原有持久层E2E和Live回归，也未宣称全部新版子视图像素验收通过。
P04 | PARTIAL | 应用增改、冲突和私有隔离已有实现；本批未取得完整MySQL集成通过证据，外部Agent创建未接通。
P05 | PARTIAL | 已接成员参数、模型适配限制、受控委派/上下文/资源；画布连线拖拽与高级授权编辑仍不完整；新数据库编译链待集成。
P06 | PARTIAL | 已接成员参数、模型适配限制、受控委派/上下文/资源；画布连线拖拽与高级授权编辑仍不完整；新数据库编译链待集成。
P07 | PARTIAL | 正式AgentScope入口、持久事件/SSE及流式展示代码已接；完整队列/数据库验证未取得通过证据，细分时间轴过滤和长正文MinIO快照仍需补齐。
P08 | PARTIAL | 正式AgentScope入口、持久事件/SSE及流式展示代码已接；完整队列/数据库验证未取得通过证据，细分时间轴过滤和长正文MinIO快照仍需补齐。
P09 | PARTIAL | 正式AgentScope入口、持久事件/SSE及流式展示代码已接；完整队列/数据库验证未取得通过证据，细分时间轴过滤和长正文MinIO快照仍需补齐。
P10 | PARTIAL | 记忆读取/注入/写回、CAS、小检查点已实现；独立记忆修订编辑/历史UI与大型检查点MinIO未完成，跨进程数据库证据未取得。
P11 | PARTIAL | 测试集版本、候选/基线Run和实际结果断言已接；批次历史页、服务重启自动续建批次未完成，当前同幂等键恢复。
P12 | PARTIAL | 固定版本发布/回滚实现；Docker发布入口和旧会话固定版本需真实隔离库验收，不等于已公网部署。
P13 | PARTIAL | 完整包导入、私有MinIO、正式沙箱协议实现；既有包原资源修订、ZIP/文件夹/二进制完整编辑尚不齐全；runsc/Linux真实逃逸/联网/额度验收未运行。
P14 | PARTIAL | 完整包导入、私有MinIO、正式沙箱协议实现；既有包原资源修订、ZIP/文件夹/二进制完整编辑尚不齐全；runsc/Linux真实逃逸/联网/额度验收未运行。
P15 | PARTIAL | 支持明确只读的Streamable HTTP JSON MCP工具执行；管理页健康、发现目录、工具JSON测试、认证及SSE型MCP响应未完成。
P16 | PARTIAL | 支持明确只读的Streamable HTTP JSON MCP工具执行；管理页健康、发现目录、工具JSON测试、认证及SSE型MCP响应未完成。
P17 | PARTIAL | 首页草稿/固定版本、同一真实Run的手机体验已接；21项服务/合同/SSR测试通过，持久库集成未验证；H5独立发布、附件/语音和手机内嵌卡片未完成。
P18 | PARTIAL | 首页草稿/固定版本、同一真实Run的手机体验已接；21项服务/合同/SSR测试通过，持久库集成未验证；H5独立发布、附件/语音和手机内嵌卡片未完成。
P19 | PRESERVED | 保留原五模态/参数/资产业务；本批未完成原有持久层E2E和Live回归，也未宣称全部新版子视图像素验收通过。
P20 | PARTIAL | 最近运行及原模型历史/统计已连接；全库会话分页、系统日志、Agent汇总统计与筛选导出未完成。
P21 | NOT_IMPLEMENTED | 外部流式/异步Agent的连接、授权、执行尚未实现；仅明确未接入的表单，不能算可用功能。
P22 | NOT_IMPLEMENTED | 知识服务连接和实际检索未实现；页面明确标注，不生成假结果。
P23 | PARTIAL | 租户/成员/空间、会话轮换、队列权限围栏已接；隔离库完整迁移验收未完成，旧归属须明确映射，不自动分配秘密。
P25 | PARTIAL | 卡片映射、草稿、固定发布/回滚已接；实际业务输出卡片插入运行和完整映射模式仍需验证/补齐。
P26 | PARTIAL | 当前为私有模板，复制解除私人模型/工具引用；平台模板发布/跨账户授权与模板全量编辑未完成。
P27 | PARTIAL | 卡片映射、草稿、固定发布/回滚已接；实际业务输出卡片插入运行和完整映射模式仍需验证/补齐。
P28 | PARTIAL | 保留真实账户设置和本地外观偏好；系统级运行/采集/保留策略后台管理未完成，不把本地偏好当平台策略。

## 147 项功能逐项索引

功能 | 页面 | 名称 | 生产验收
--- | --- | --- | ---
F-00-01 | P00 | 保留首页输入区 | NOT_RUN
F-00-02 | P00 | 需求文档 | NOT_RUN
F-00-03 | P00 | 对话式展开 | NOT_RUN
F-00-04 | P00 | 生成配置进度 | NOT_RUN
F-00-05 | P00 | 配置编辑 | NOT_RUN
F-00-06 | P00 | 多轮修订 | NOT_RUN
F-00-07 | P00 | Skills 关联 | NOT_RUN
F-00-08 | P00 | 独立 Skill 副本 | NOT_RUN
F-00-09 | P00 | MCP 工具关联 | NOT_RUN
F-00-10 | P00 | 保存与继续编辑 | NOT_RUN
F-00-11 | P00 | 最近执行记录 | NOT_RUN
F-00-12 | P00 | 移除模板预览 | NOT_RUN
F-01-01 | P01 | 已发布应用浏览 | NOT_RUN
F-01-02 | P01 | 应用筛选与分页 | NOT_RUN
F-01-03 | P01 | 打开应用 | NOT_RUN
F-01-04 | P01 | 进入操场 | NOT_RUN
F-02-01 | P02 | 查看应用资料 | NOT_RUN
F-02-02 | P02 | 开始体验 | NOT_RUN
F-02-03 | P02 | 编辑与运行入口 | NOT_RUN
F-03-01 | P03 | 单模型对话 | NOT_RUN
F-03-02 | P03 | 双模型对比 | NOT_RUN
F-03-03 | P03 | 参数滑块 | NOT_RUN
F-03-04 | P03 | 系统提示词模板 | NOT_RUN
F-03-05 | P03 | 轮次快照 | NOT_RUN
F-03-06 | P03 | 模态入口 | NOT_RUN
F-03-07 | P03 | 会话资产与导出 | NOT_RUN
F-03-08 | P03 | 新对话保护 | NOT_RUN
F-04-01 | P04 | 应用列表 | NOT_RUN
F-04-02 | P04 | 切换展示 | NOT_RUN
F-04-03 | P04 | 创建应用 | NOT_RUN
F-04-04 | P04 | 编辑应用 | NOT_RUN
F-04-05 | P04 | 外部 Agent 入口 | NOT_RUN
F-05-01 | P05 | 关系画布 | NOT_RUN
F-05-02 | P05 | 选择成员 | NOT_RUN
F-05-03 | P05 | 编辑委派 | NOT_RUN
F-05-04 | P05 | 添加成员 | NOT_RUN
F-05-05 | P05 | 画布查看 | NOT_RUN
F-05-06 | P05 | 查看运行 | NOT_RUN
F-06-01 | P06 | 成员基础信息 | NOT_RUN
F-06-02 | P06 | 模型与采样 | NOT_RUN
F-06-03 | P06 | 输出/上下文 | NOT_RUN
F-06-04 | P06 | 运行限制 | NOT_RUN
F-06-05 | P06 | 资源绑定 | NOT_RUN
F-06-06 | P06 | 成员复制与移除 | NOT_RUN
F-06-07 | P06 | 保存与放弃 | NOT_RUN
F-07-01 | P07 | 选择调试版本 | NOT_RUN
F-07-02 | P07 | 问题输入与示例 | NOT_RUN
F-07-03 | P07 | 执行关联 | NOT_RUN
F-07-04 | P07 | 新建调试会话 | NOT_RUN
F-08-01 | P08 | 运行切换 | NOT_RUN
F-08-02 | P08 | 节点时间轴 | NOT_RUN
F-08-03 | P08 | 节点详情 | NOT_RUN
F-08-04 | P08 | 上下文/记忆入口 | NOT_RUN
F-08-05 | P08 | 复制与导出 | NOT_RUN
F-09-01 | P09 | 最终请求 | NOT_RUN
F-09-02 | P09 | 来源追踪 | NOT_RUN
F-09-03 | P09 | 压缩与资源证据 | NOT_RUN
F-09-04 | P09 | 导出上下文 | NOT_RUN
F-10-01 | P10 | 长期记忆列表 | NOT_RUN
F-10-02 | P10 | 新建/编辑修订 | NOT_RUN
F-10-03 | P10 | 历史与检查点 | NOT_RUN
F-11-01 | P11 | 测试用例 | NOT_RUN
F-11-02 | P11 | 规则验证 | NOT_RUN
F-11-03 | P11 | 候选结果 | NOT_RUN
F-11-04 | P11 | 发布前查看 | NOT_RUN
F-12-01 | P12 | 版本列表 | NOT_RUN
F-12-02 | P12 | 发布确认 | NOT_RUN
F-12-03 | P12 | 回滚入口 | NOT_RUN
F-12-04 | P12 | 版本差异入口 | NOT_RUN
F-12-05 | P12 | 手机体验入口 | NOT_RUN
F-13-01 | P13 | 资源包检索 | NOT_RUN
F-13-02 | P13 | 新建标准包 | NOT_RUN
F-13-03 | P13 | 导入资源包 | NOT_RUN
F-13-04 | P13 | 示例库 | NOT_RUN
F-13-05 | P13 | 列表导出 | NOT_RUN
F-13-06 | P13 | 原型容量/路径校验 | NOT_RUN
F-14-01 | P14 | 包文件树 | NOT_RUN
F-14-02 | P14 | 新建 Python | NOT_RUN
F-14-03 | P14 | 新建普通文件/目录 | NOT_RUN
F-14-04 | P14 | 多标签编辑 | NOT_RUN
F-14-05 | P14 | 文档预览与引用 | NOT_RUN
F-14-06 | P14 | 二进制文件 | NOT_RUN
F-14-07 | P14 | 重命名/移动 | NOT_RUN
F-14-08 | P14 | 删除文件/目录 | NOT_RUN
F-14-09 | P14 | 文件导入 | NOT_RUN
F-14-10 | P14 | 元数据编辑 | NOT_RUN
F-14-11 | P14 | 结构检查 | NOT_RUN
F-14-12 | P14 | 完整包版本 | NOT_RUN
F-14-13 | P14 | 未保存保护 | NOT_RUN
F-14-14 | P14 | 脚本执行边界 | NOT_RUN
F-15-01 | P15 | 连接登记 | NOT_RUN
F-15-02 | P15 | 独立状态 | NOT_RUN
F-15-03 | P15 | 工具入口 | NOT_RUN
F-16-01 | P16 | 选择工具 | NOT_RUN
F-16-02 | P16 | JSON 校验 | NOT_RUN
F-16-03 | P16 | 查看响应示例 | NOT_RUN
F-16-04 | P16 | 导出配置 | NOT_RUN
F-16-05 | P16 | 目录缺失 | NOT_RUN
F-17-01 | P17 | 默认 Mock 业务数据 | NOT_RUN
F-17-02 | P17 | 场景切换 | NOT_RUN
F-17-03 | P17 | 手机布局来源 | NOT_RUN
F-17-04 | P17 | 对话与首页切换 | NOT_RUN
F-17-05 | P17 | 四类观察 | NOT_RUN
F-17-06 | P17 | 回放/新会话 | NOT_RUN
F-17-07 | P17 | 观测联动/导出 | NOT_RUN
F-17-08 | P17 | 附件/语音能力 | NOT_RUN
F-18-01 | P18 | 五类手机首页 | NOT_RUN
F-18-02 | P18 | 首屏与输入配置 | NOT_RUN
F-18-03 | P18 | 快捷提问 | NOT_RUN
F-18-04 | P18 | 服务模块与卡片 | NOT_RUN
F-18-05 | P18 | 另存/重命名模板 | NOT_RUN
F-18-06 | P18 | 草稿实时预览 | NOT_RUN
F-18-07 | P18 | 首页发布/回滚 | NOT_RUN
F-18-08 | P18 | H5 配置 | NOT_RUN
F-18-09 | P18 | 体验草稿 | NOT_RUN
F-19-01 | P19 | 厂商连接 | NOT_RUN
F-19-02 | P19 | 模型目录 | NOT_RUN
F-19-03 | P19 | 凭据入口 | NOT_RUN
F-20-01 | P20 | 分类与 Agent 联动 | NOT_RUN
F-20-02 | P20 | 会话浏览 | NOT_RUN
F-20-03 | P20 | 运行与消息 | NOT_RUN
F-20-04 | P20 | 真实关联详情 | NOT_RUN
F-20-05 | P20 | 模型调用视图 | NOT_RUN
F-20-06 | P20 | 系统日志 | NOT_RUN
F-20-07 | P20 | 统计 | NOT_RUN
F-20-08 | P20 | 导出筛选结果 | NOT_RUN
F-20-09 | P20 | 分页与重置 | NOT_RUN
F-21-01 | P21 | 连接配置 | NOT_RUN
F-21-02 | P21 | 观测边界 | NOT_RUN
F-22-01 | P22 | 知识服务连接 | NOT_RUN
F-22-02 | P22 | 检索入口 | NOT_RUN
F-23-01 | P23 | 空间列表 | NOT_RUN
F-23-02 | P23 | 新建空间 | NOT_RUN
F-23-03 | P23 | 成员与角色 | NOT_RUN
F-23-04 | P23 | 全局空间入口 | NOT_RUN
F-25-01 | P25 | 模板列表 | NOT_RUN
F-25-02 | P25 | 新建结果卡片 | NOT_RUN
F-25-03 | P25 | 预览与编辑 | NOT_RUN
F-25-04 | P25 | 卡片版本与发布 | NOT_RUN
F-26-01 | P26 | 模板分类浏览 | NOT_RUN
F-26-02 | P26 | 使用模板 | NOT_RUN
F-27-01 | P27 | 基本与样式配置 | NOT_RUN
F-27-02 | P27 | 字段映射 | NOT_RUN
F-27-03 | P27 | 草稿保存 | NOT_RUN
F-28-01 | P28 | 基本设置 | NOT_RUN
F-28-02 | P28 | 外观设置 | NOT_RUN
F-28-03 | P28 | 本地数据 | NOT_RUN

## 264 项动作逐项索引

动作 | 入口 | 页面 | 生产验收
--- | --- | --- | ---
ACT-001 | parameter-default | P03,P06 | NOT_RUN
ACT-002 | go | P00,P01,P02,P03,P04,P05,P06,P07,P08,P10,P11,P12,P14,P17,P18 | NOT_RUN
ACT-003 | sidebar | 全局 | NOT_RUN
ACT-004 | sidebar-close | 全局 | NOT_RUN
ACT-005 | collapse | 全局 | NOT_RUN
ACT-006 | close-modal | 全局 | NOT_RUN
ACT-007 | modal-keep | 全局 | NOT_RUN
ACT-008 | modal-discard | 全局 | NOT_RUN
ACT-009 | select | P01,P03,P04,P06,P07,P08,P09,P10,P11,P13,P15,P16,P17,P18,P20,P21,P23,P25,P27,P28 | NOT_RUN
ACT-010 | choose | P01,P03,P04,P06,P07,P08,P09,P10,P11,P13,P15,P16,P17,P18,P20,P21,P23,P25,P27,P28 | NOT_RUN
ACT-011 | tab | P03,P08,P09,P10,P17,P18,P19,P20 | NOT_RUN
ACT-012 | segment | P03,P04,P05,P17,P20,P26 | NOT_RUN
ACT-013 | demo-single | 全局 | NOT_RUN
ACT-014 | confirm-demo-single | 全局 | NOT_RUN
ACT-015 | demo-dual | 全局 | NOT_RUN
ACT-016 | demo-partial | 全局 | NOT_RUN
ACT-017 | confirm-example | 全局 | NOT_RUN
ACT-018 | preview-state | 全局 | NOT_RUN
ACT-019 | reset-state | P04 | NOT_RUN
ACT-020 | workspace | 全局 | NOT_RUN
ACT-021 | account | 全局 | NOT_RUN
ACT-022 | command | 全局 | NOT_RUN
ACT-023 | clear-filter | P00,P01,P04,P10,P13,P15,P18,P19,P23,P25,P26 | NOT_RUN
ACT-024 | debug | P03 | NOT_RUN
ACT-025 | new-model-chat | P03 | NOT_RUN
ACT-026 | confirm-new-model-chat | 全局 | NOT_RUN
ACT-027 | retry-branch | 全局 | NOT_RUN
ACT-028 | copy-answer | P03 | NOT_RUN
ACT-029 | inspect-answer | P03 | NOT_RUN
ACT-030 | assets | P03 | NOT_RUN
ACT-031 | export-chat | 全局 | NOT_RUN
ACT-032 | attachment | P03 | NOT_RUN
ACT-033 | templates | P03 | NOT_RUN
ACT-034 | insert-template | 全局 | NOT_RUN
ACT-035 | open-app | P01 | NOT_RUN
ACT-036 | edit-app | P02,P04 | NOT_RUN
ACT-037 | experience-start | P02 | NOT_RUN
ACT-038 | create-app | P04,P26 | NOT_RUN
ACT-039 | confirm-create-app | 全局 | NOT_RUN
ACT-040 | select-member | P05,P06 | NOT_RUN
ACT-041 | save-draft | P05,P06,P07,P11,P12 | NOT_RUN
ACT-042 | discard-draft | P06 | NOT_RUN
ACT-043 | confirm-discard | 全局 | NOT_RUN
ACT-044 | nav-discard | 全局 | NOT_RUN
ACT-045 | nav-save | 全局 | NOT_RUN
ACT-046 | add-member | P05,P06 | NOT_RUN
ACT-047 | confirm-add-member | 全局 | NOT_RUN
ACT-048 | duplicate-member | P06 | NOT_RUN
ACT-049 | remove-member | P06 | NOT_RUN
ACT-050 | confirm-remove-member | 全局 | NOT_RUN
ACT-051 | edit-relations | P05 | NOT_RUN
ACT-052 | save-relations | 全局 | NOT_RUN
ACT-053 | zoom-in | P05 | NOT_RUN
ACT-054 | zoom-out | P05 | NOT_RUN
ACT-055 | zoom-reset | P05 | NOT_RUN
ACT-056 | agent-example | P07 | NOT_RUN
ACT-057 | new-agent-chat | P07 | NOT_RUN
ACT-058 | confirm-new-agent | 全局 | NOT_RUN
ACT-059 | select-trace | P08 | NOT_RUN
ACT-060 | copy-run | P08 | NOT_RUN
ACT-061 | inspect-run | P07 | NOT_RUN
ACT-062 | copy-code | P09,P16 | NOT_RUN
ACT-063 | export-context | P09 | NOT_RUN
ACT-064 | export-draft | P04 | NOT_RUN
ACT-065 | unknown-result | 全局 | NOT_RUN
ACT-066 | failed-run | 全局 | NOT_RUN
ACT-067 | new-memory | P10 | NOT_RUN
ACT-068 | edit-memory | P10 | NOT_RUN
ACT-069 | save-memory | 全局 | NOT_RUN
ACT-070 | run-tests | P11 | NOT_RUN
ACT-071 | case-detail | P11 | NOT_RUN
ACT-072 | new-case | P11 | NOT_RUN
ACT-073 | save-case | 全局 | NOT_RUN
ACT-074 | publish | P12 | NOT_RUN
ACT-075 | confirm-publish | 全局 | NOT_RUN
ACT-076 | rollback | 全局 | NOT_RUN
ACT-077 | confirm-rollback | 全局 | NOT_RUN
ACT-078 | version-diff | P12 | NOT_RUN
ACT-079 | open-skill | P13 | NOT_RUN
ACT-080 | new-skill | P13 | NOT_RUN
ACT-081 | confirm-new-skill | 全局 | NOT_RUN
ACT-082 | save-skill | 全局 | NOT_RUN
ACT-083 | export-skill | 全局 | NOT_RUN
ACT-084 | skill-history | 全局 | NOT_RUN
ACT-085 | skill-old | 全局 | NOT_RUN
ACT-086 | skill-test-info | 全局 | NOT_RUN
ACT-087 | import-skill | P13 | NOT_RUN
ACT-088 | confirm-import | 全局 | NOT_RUN
ACT-089 | open-mcp | P15 | NOT_RUN
ACT-090 | new-mcp | P15 | NOT_RUN
ACT-091 | save-mcp | 全局 | NOT_RUN
ACT-092 | validate-tool | P16 | NOT_RUN
ACT-093 | tool-example | P16 | NOT_RUN
ACT-094 | export-mcp | P16 | NOT_RUN
ACT-095 | phone-example | 全局 | NOT_RUN
ACT-096 | new-phone-session | P17 | NOT_RUN
ACT-097 | confirm-new-phone | 全局 | NOT_RUN
ACT-098 | save-experience | P18 | NOT_RUN
ACT-099 | save-card-library | 全局 | NOT_RUN
ACT-100 | preview-home-config | 全局 | NOT_RUN
ACT-101 | open-home-link | P18 | NOT_RUN
ACT-102 | copy-home-link | 全局 | NOT_RUN
ACT-103 | mark-home-link | 全局 | NOT_RUN
ACT-104 | preview-card-template | P25 | NOT_RUN
ACT-105 | card-version-history | P25,P27 | NOT_RUN
ACT-106 | publish-card-template | P25 | NOT_RUN
ACT-107 | public-providers | P19 | NOT_RUN
ACT-108 | provider-config | 全局 | NOT_RUN
ACT-109 | custom-provider | P19 | NOT_RUN
ACT-110 | edit-provider | P19 | NOT_RUN
ACT-111 | save-provider | 全局 | NOT_RUN
ACT-112 | model-info | P19 | NOT_RUN
ACT-113 | credential-info | P19 | NOT_RUN
ACT-114 | export-records | 全局 | NOT_RUN
ACT-115 | save-external | P21 | NOT_RUN
ACT-116 | knowledge-connect | P22 | NOT_RUN
ACT-117 | save-knowledge | 全局 | NOT_RUN
ACT-118 | new-space | P23 | NOT_RUN
ACT-119 | save-space | 全局 | NOT_RUN
ACT-120 | space-members | P23 | NOT_RUN
ACT-121 | save-checks | 全局 | NOT_RUN
ACT-122 | export-delivery | 全局 | NOT_RUN
ACT-123 | unavailable | P22 | NOT_RUN
ACT-124 | app-menu | 全局 | NOT_RUN
ACT-125 | open-quick-options | 全局 | NOT_RUN
ACT-126 | use-design-template | P26 | NOT_RUN
ACT-127 | template-details | P26 | NOT_RUN
ACT-128 | design-switch | P18,P28 | NOT_RUN
ACT-129 | home-background | P18 | NOT_RUN
ACT-130 | move-module | 全局 | NOT_RUN
ACT-131 | move-section | P18 | NOT_RUN
ACT-132 | edit-home-module | 全局 | NOT_RUN
ACT-133 | add-home-module | 全局 | NOT_RUN
ACT-134 | save-home-module | 全局 | NOT_RUN
ACT-135 | full-home-preview | P18 | NOT_RUN
ACT-136 | apply-home-preset | 全局 | NOT_RUN
ACT-137 | new-home-link | P18 | NOT_RUN
ACT-138 | save-home-link | 全局 | NOT_RUN
ACT-139 | edit-design-card | P25 | NOT_RUN
ACT-140 | new-design-card | P25 | NOT_RUN
ACT-141 | create-design-card | 全局 | NOT_RUN
ACT-142 | card-tone | P27 | NOT_RUN
ACT-143 | add-card-field | P27 | NOT_RUN
ACT-144 | remove-card-field | P27 | NOT_RUN
ACT-145 | save-design-card | P27 | NOT_RUN
ACT-146 | confirm-card-publish | 全局 | NOT_RUN
ACT-147 | play-experience | P17 | NOT_RUN
ACT-148 | stop-experience | 全局 | NOT_RUN
ACT-149 | export-phone-run | P17 | NOT_RUN
ACT-150 | notifications | 全局 | NOT_RUN
ACT-151 | settings-tab | P28 | NOT_RUN
ACT-152 | save-ui-settings | P28 | NOT_RUN
ACT-153 | white-theme | P28 | NOT_RUN
ACT-154 | export-design-data | P28 | NOT_RUN
ACT-155 | confirm-reset-design | P28 | NOT_RUN
ACT-156 | reset-design-data | 全局 | NOT_RUN
ACT-157 | design-states | 全局 | NOT_RUN
ACT-158 | mobile-template-apply | P18 | NOT_RUN
ACT-159 | mobile-template-preview | P18 | NOT_RUN
ACT-160 | mobile-template-save | P18 | NOT_RUN
ACT-161 | mobile-template-save-confirm | 全局 | NOT_RUN
ACT-162 | mobile-template-rename | 全局 | NOT_RUN
ACT-163 | mobile-template-rename-confirm | 全局 | NOT_RUN
ACT-164 | mobile-source-confirm | 全局 | NOT_RUN
ACT-165 | mobile-experience-draft | P18 | NOT_RUN
ACT-166 | mobile-start-draft-confirm | 全局 | NOT_RUN
ACT-167 | mobile-home-publish | P18 | NOT_RUN
ACT-168 | mobile-home-publish-confirm | 全局 | NOT_RUN
ACT-169 | mobile-version-preview | 全局 | NOT_RUN
ACT-170 | mobile-version-rollback | 全局 | NOT_RUN
ACT-171 | mobile-version-rollback-confirm | 全局 | NOT_RUN
ACT-172 | mobile-bind-h5 | P18 | NOT_RUN
ACT-173 | mobile-open-h5 | 全局 | NOT_RUN
ACT-174 | mobile-history | P17 | NOT_RUN
ACT-175 | mobile-attachment | P17 | NOT_RUN
ACT-176 | mobile-voice | 全局 | NOT_RUN
ACT-177 | demo-details | 全局 | NOT_RUN
ACT-178 | ui-page | P00,P01,P04,P10,P11,P12,P13,P15,P18,P19,P20,P23,P25,P26 | NOT_RUN
ACT-179 | ui-page-jump | P00,P01,P04,P10,P11,P12,P13,P15,P18,P19,P20,P23,P25,P26 | NOT_RUN
ACT-180 | observe-session | P20 | NOT_RUN
ACT-181 | observe-reset | P20 | NOT_RUN
ACT-182 | mock-run-detail | P00,P20 | NOT_RUN
ACT-183 | mock-trace | P00,P20 | NOT_RUN
ACT-184 | mock-call-detail | P20 | NOT_RUN
ACT-185 | mock-log-detail | P20 | NOT_RUN
ACT-186 | mock-state-confirm | 全局 | NOT_RUN
ACT-187 | mock-open-observe | P17 | NOT_RUN
ACT-188 | export-observe-mock | P20 | NOT_RUN
ACT-189 | export-mock-trace | 全局 | NOT_RUN
ACT-190 | export-mock-context | 全局 | NOT_RUN
ACT-191 | hb-seed | P00 | NOT_RUN
ACT-192 | hb-template | P00 | NOT_RUN
ACT-193 | hb-home | P00 | NOT_RUN
ACT-194 | hb-resume | 全局 | NOT_RUN
ACT-195 | hb-replace-start | 全局 | NOT_RUN
ACT-196 | hb-new | P00 | NOT_RUN
ACT-197 | hb-reset | 全局 | NOT_RUN
ACT-198 | hb-tab | P00 | NOT_RUN
ACT-199 | hb-pane | P00 | NOT_RUN
ACT-200 | hb-link-skills | P00 | NOT_RUN
ACT-201 | hb-link-mcp | P00 | NOT_RUN
ACT-202 | hb-apply-resources | 全局 | NOT_RUN
ACT-203 | hb-new-skill | P00 | NOT_RUN
ACT-204 | hb-edit-skill | P00 | NOT_RUN
ACT-205 | hb-save-skill | 全局 | NOT_RUN
ACT-206 | hb-skill-mode | 全局 | NOT_RUN
ACT-207 | hb-unlink-skill | P00 | NOT_RUN
ACT-208 | hb-unlink-mcp | P00 | NOT_RUN
ACT-209 | hb-copy-prompt | P00 | NOT_RUN
ACT-210 | hb-save | P00 | NOT_RUN
ACT-211 | hb-save-copy | 全局 | NOT_RUN
ACT-212 | hb-open-agent | P00 | NOT_RUN
ACT-213 | hb-export | P00 | NOT_RUN
ACT-214 | hb-undo | 全局 | NOT_RUN
ACT-215 | hb-nav-keep | 全局 | NOT_RUN
ACT-216 | hb-nav-save | 全局 | NOT_RUN
ACT-217 | hb-observe-all | P00 | NOT_RUN
ACT-218 | hb-attach | P00 | NOT_RUN
ACT-219 | hb-remove-attachment | 全局 | NOT_RUN
ACT-220 | sp-examples | P13 | NOT_RUN
ACT-221 | sp-create-confirm | 全局 | NOT_RUN
ACT-222 | sp-file-select | P14 | NOT_RUN
ACT-223 | sp-folder-toggle | P14 | NOT_RUN
ACT-224 | sp-file-close | P14 | NOT_RUN
ACT-225 | sp-editor-mode | P14 | NOT_RUN
ACT-226 | sp-new-file | P14 | NOT_RUN
ACT-227 | sp-new-python | P14 | NOT_RUN
ACT-228 | sp-new-folder | P14 | NOT_RUN
ACT-229 | sp-file-confirm | 全局 | NOT_RUN
ACT-230 | sp-file-menu | P14 | NOT_RUN
ACT-231 | sp-folder-menu | P14 | NOT_RUN
ACT-232 | sp-menu-add | 全局 | NOT_RUN
ACT-233 | sp-menu-folder | 全局 | NOT_RUN
ACT-234 | sp-menu-download | 全局 | NOT_RUN
ACT-235 | sp-download-file | 全局 | NOT_RUN
ACT-236 | sp-rename | 全局 | NOT_RUN
ACT-237 | sp-rename-confirm | 全局 | NOT_RUN
ACT-238 | sp-delete | 全局 | NOT_RUN
ACT-239 | sp-delete-confirm | 全局 | NOT_RUN
ACT-240 | sp-metadata | P14 | NOT_RUN
ACT-241 | sp-metadata-confirm | 全局 | NOT_RUN
ACT-242 | sp-validate | P14 | NOT_RUN
ACT-243 | sp-save | P14 | NOT_RUN
ACT-244 | sp-check-close | P14 | NOT_RUN
ACT-245 | sp-aux-close | 全局 | NOT_RUN
ACT-246 | sp-aux-discard | 全局 | NOT_RUN
ACT-247 | sp-aux-keep | 全局 | NOT_RUN
ACT-248 | sp-editor-close | 全局 | NOT_RUN
ACT-249 | sp-editor-discard | 全局 | NOT_RUN
ACT-250 | sp-nav-save | 全局 | NOT_RUN
ACT-251 | sp-nav-discard | 全局 | NOT_RUN
ACT-252 | sp-import-files | P14 | NOT_RUN
ACT-253 | sp-pick-zip | 全局 | NOT_RUN
ACT-254 | sp-pick-directory | 全局 | NOT_RUN
ACT-255 | sp-pick-files | 全局 | NOT_RUN
ACT-256 | sp-import-confirm | 全局 | NOT_RUN
ACT-257 | sp-example-import | 全局 | NOT_RUN
ACT-258 | sp-example-download | 全局 | NOT_RUN
ACT-259 | sp-export | P14 | NOT_RUN
ACT-260 | sp-export-row | P13 | NOT_RUN
ACT-261 | sp-history | P14 | NOT_RUN
ACT-262 | sp-history-open | 全局 | NOT_RUN
ACT-263 | sp-history-export | 全局 | NOT_RUN
ACT-264 | sp-open-ref | P14 | NOT_RUN

## 62 条验收

验收 | 场景 | 状态
--- | --- | ---
AC-01 | 页面导航与未保存保护 | NOT_RUN
AC-02 | 全局搜索与页面定位 | NOT_RUN
AC-03 | 侧栏与空间信息 | NOT_RUN
AC-04 | 首页需求创建 Agent | NOT_RUN
AC-05 | 快捷提问或模板开始创建 | NOT_RUN
AC-06 | 需求文档添加与移除 | NOT_RUN
AC-07 | 多轮修订与撤销 | NOT_RUN
AC-08 | 系统提示词手工编辑 | NOT_RUN
AC-09 | 首页关联与取消 Skills | NOT_RUN
AC-10 | 首页编辑共享 Skill 副本 | NOT_RUN
AC-11 | 首页新建 Skill 包 | NOT_RUN
AC-12 | 首页关联 MCP 工具 | NOT_RUN
AC-13 | 保存、返回首页与继续创建 | NOT_RUN
AC-14 | 操场手工创建应用 | NOT_RUN
AC-15 | 应用筛选、视图与分页 | NOT_RUN
AC-16 | 跨应用切换 | NOT_RUN
AC-17 | 成员新增、复制与移除 | NOT_RUN
AC-18 | 允许委派关系编辑 | NOT_RUN
AC-19 | 成员参数与资源保存 | NOT_RUN
AC-20 | 应用调试与本轮链路 | NOT_RUN
AC-21 | 测试用例新增与验证 | NOT_RUN
AC-22 | 发布应用版本 | NOT_RUN
AC-23 | 回滚应用入口 | NOT_RUN
AC-24 | 手机首页模板选择 | NOT_RUN
AC-25 | 手机首页配置与实时预览 | NOT_RUN
AC-26 | 自定义手机模板另存与命名 | NOT_RUN
AC-27 | H5 配置与绑定 | NOT_RUN
AC-28 | 手机首页发布与回滚 | NOT_RUN
AC-29 | 体验指定首页与新会话 | NOT_RUN
AC-30 | 智能体验 Mock 与观察 | NOT_RUN
AC-31 | 新建与预览业务卡片 | NOT_RUN
AC-32 | 卡片字段映射与版本 | NOT_RUN
AC-33 | 创建标准 Skill 包 | NOT_RUN
AC-34 | 创建 Python/文件/文件夹 | NOT_RUN
AC-35 | Skill 多文件编辑与预览 | NOT_RUN
AC-36 | Skill 元数据与结构校验 | NOT_RUN
AC-37 | Skill 文件重命名/移动/删除 | NOT_RUN
AC-38 | 导入 Skill ZIP/文件夹 | NOT_RUN
AC-39 | 向当前 Skill 导入文件 | NOT_RUN
AC-40 | Skill 示例库下载与导入 | NOT_RUN
AC-41 | Skill 保存版本与历史导出 | NOT_RUN
AC-42 | Skill 未保存离开 | NOT_RUN
AC-43 | 登记 MCP 并查看目录 | NOT_RUN
AC-44 | 工具输入校验与示例响应 | NOT_RUN
AC-45 | 模型连接与凭据引用 | NOT_RUN
AC-46 | 单/双模型对话与参数 | NOT_RUN
AC-47 | 历史模型快照与新对话 | NOT_RUN
AC-48 | 观测分类到会话再到运行 | NOT_RUN
AC-49 | 调用链与上下文证据查看 | NOT_RUN
AC-50 | 模型调用、系统日志与统计 | NOT_RUN
AC-51 | 长期记忆修订 | NOT_RUN
AC-52 | 外部 Agent 与知识服务接入 | NOT_RUN
AC-53 | 空间创建与成员查看 | NOT_RUN
AC-54 | 显示设置与本地配置导出/重置 | NOT_RUN
AC-55 | 主视口 | NOT_RUN
AC-56 | 视觉基准 | NOT_RUN
AC-57 | 输入与权限 | NOT_RUN
AC-58 | 模块范围 | NOT_RUN
AC-59 | Mock隔离 | NOT_RUN
AC-60 | 无整页溢出 | NOT_RUN
AC-61 | 可访问操作 | NOT_RUN
AC-62 | 素材和版本 | NOT_RUN

详细“页面/动作→前端→API→数据表→测试文件”见同目录 coverage.json。测试文件存在不代表已执行通过；本批真实命令结果另见 IMPLEMENTATION-20260927.md。
