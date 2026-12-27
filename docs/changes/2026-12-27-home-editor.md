# 首页配置、图标与会话记录

## 行为变化

- [首页编辑器](../../studio-web/src/features/experience/MobileHomePage.tsx)直接打开配置。顶部保留状态、版本记录、删除、保存和发布。版本记录按需读取。已发布版本有新修改时显示草稿，保存后才能发布。
- [首页配置](../../studio-web/src/features/experience/HomeConfiguration.tsx)平铺五种内置风格，默认智能体可搜索。手机预览使用紧凑标题和单行输入框。草稿中的会话记录展示空态，只有独立 H5 和智能体验记录栏可以读取有权限的历史。
- 首页预览与 [H5](../../studio-mobile/src/components/HistoryDrawer.tsx)使用侧滑抽屉。智能体验记录栏收折时保留分页和预览实例。记录入口保留无障碍名称，悬停不再弹出标签，系统启用减少动态效果时直接切换。
- 会话记录与附件可切换，语音输入暂时禁用。新首页默认显示附件。旧首页曾固定保存 `showAttachments=false`，实际一直显示入口。旧快照维持原有显示，新保存的文档使用 `inputsVersion=1` 和实际开关值。关闭入口不影响历史下载权限。

## 自定义图标

沿用[渠道合同](../../studio-contracts/docs/experience-api.md#首页图标)和工作台已有的私有图片存储。[上传逻辑](../../studio-web/src/shared/lib/useIconUpload.ts)与智能体编辑器共用。首屏支持上传、更换、恢复默认，失败保留上次选择。PNG、JPEG、WebP 最大 5 MiB，服务端居中裁剪为 256 × 256 PNG。切换首页风格保留已上传的图标。恢复默认后，保存时省略 `iconAssetId`。

[首页保存](../../studio-platform-java/src/main/java/io/agentstudio/platform/channels/MobileHomes.java)校验资产归属。图标随首页版本固定，已发布体验需更新绑定版本后才能使用新图标。两个 [H5 渠道](../../studio-platform-java/src/main/java/io/agentstudio/platform/channels/ChannelIcons.java)从当前凭证或已授权的历史会话确定图标。读图接口不接收资产 ID。对象存储读取在事务外完成。未配置图片时零请求，读取失败回退默认标志。图片不进入消息、执行网关或模型请求。未新增表或改写历史数据。

## 验证

- 工作台运行 `pnpm build`，类型检查和生产构建通过，存在共享 UI 分块大小告警。定向运行 `pnpm exec vitest run`，首页编辑、图标、记录折叠、分页与独立预览共 8 个文件 51 项通过。全量 `pnpm test` 期间 1,205 项通过、3 项失败。工具表单、A2UI 和广场跨客户端用例随后分别定向复跑通过。
- H5 运行 `pnpm test`，15 个文件共 96 项通过。`VITE_STUDIO_PARENT_ORIGINS=http://127.0.0.1:5180 pnpm build` 通过。
- 合同的首页与渠道定向测试 25 项 Node、4 项 Java 通过。全量 `pnpm test` 复核 432 项中 431 项通过，知识库合同在严格模式下缺少 `text` 属性声明。
- 隔离构建目录运行 `./mvnw -pl studio-platform-java -am verify` 并限定相关测试。平台 42 项、合同 1 项通过。使用 H2 和受控对象存储验证保存、发布、双渠道 HTTP 取图、跨用户拒绝和历史版本固定。对本机预览包再次执行 43 项均通过。
- 使用现有 Chrome 核查工作台 1920×1080、1440×900、1120 宽和 390×844 布局。手机宽度下五种风格同排。独立 H5 在原开发服务上用受控数据验证，页头与欢迎区共一次读图，记录抽屉展开和收起各 200 毫秒，Esc 关闭后焦点回到入口。
- Chrome 扩展未开放本地文件访问，验证到实际页面唤起文件选择器为止。上传、失败保留与保存回读由自动化用例覆盖。未写入用户首页、上传真实文件、调用智能体、测试物理手机或发布到生产。
- 运行 `python3 studio-deploy/check_source_secrets.py --include-dist` 与 `python3 studio-deploy/check_business_storage.py`，两项均无命中。对本次修改路径运行 `git diff --check` 通过。

## 本机预览与回退

验证后仅将本机原 18100 切换至 `ecb5e79e565e`。核对运行制品和 `/healthz` 返回 200。两个渠道未携带凭证请求 `/icon` 均返回 401。保持原库、原网关和共享构建目录不变。正式发布需走工程统一构建。

本机原 18100 保留改动前包 `58c4943fb4` 与附件开关版 `85c8eada7abd`。图标版预览包按原运行包隔离本次差异，清单保存在本机 `output/home-icons-java-1227/provenance.json`。紧急停用图标时先停用上传入口，保留已存图标的读取合同和私有资产。回到旧包前先核实已有文档兼容性，旧版严格校验会拒绝新增字段。工作台和 H5 同步恢复对应组件并重建。无需删除历史版本或回退数据库。
