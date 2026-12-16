# 为平台准备离线图片 OCR

在 `project/` 执行。准备机需预装 Node.js ≥22.12（验证版本 24.18.0）、pnpm 10.32.0，且有本修订的离线 pnpm store。可从已完成本仓库 Web 冻结安装的可信构建机复用或转移 store。目标机仅需与其系统和架构匹配的 Node.js 及下方生成的完整依赖目录。

```sh
runtime="$PWD/.local/asset-ocr"
node studio-platform-java/tools/asset-ocr-runtime.cjs prepare "$runtime"
export STUDIO_ASSET_OCR_NODE="$(node -p 'process.execPath')"
export STUDIO_ASSET_OCR_MODULES="$runtime/node_modules"
```

使用自备 store 时，在 `prepare "$runtime"` 后追加 store 绝对路径（指向包含 `v10/` 的目录）。目标须不存在或为空。升级时准备新目录，切换两项环境变量再重启平台。回退时改回原路径并重启。

脚本读取 `studio-web/package.json` 和 `pnpm-lock.yaml`，仅选 OCR 四个直接依赖，保留锁定的传递依赖和完整性信息。离线冻结安装禁用生命周期脚本，不依赖或写入 Web 的 `node_modules`。自检通过后输出独立目录。当前锁定 Tesseract.js 6.0.1、core 6.0.0、简体中文和英文语言包各 1.0.0。升级时同步核对 `src/main/resources/asset-ocr/recognize.cjs` 的版本和语言包 SHA-256。

启动本地预览时在同一终端注入两项变量。使用平台容器时，另行提供可用的 Linux Node.js 运行时和完整依赖树，使用容器内的两个绝对路径。平台用户应能执行 Node、只读访问模块，避免引入可由业务用户改写的目录。仅复制平台 JAR 或 Web 静态资源无法提供这些依赖。

## 最短诊断

在同一修订的源码目录执行。检查会读取依赖树并将内置白色测试图送入平台识别脚本，校验两份本地语言包及 Worker、WASM 加载。成功输出 `OCR OK`、包数及路径。此步骤不访问用户资产，也不验证业务接口。

```sh
"${STUDIO_ASSET_OCR_NODE:?}" studio-platform-java/tools/asset-ocr-runtime.cjs check "$(dirname "${STUDIO_ASSET_OCR_MODULES:?}")"
```

冻结安装失败时检查 pnpm 版本、store 完整性与访问权限。出现 `OCR_UNAVAILABLE` 时核对平台进程实际收到的路径和权限。出现 `OCR_FAILED` 时检查依赖树和版本，必要时在新目录重新准备。需要验证识别内容时，可配置 JDK 和中文字体后运行 `node --test studio-platform-java/src/test/asset-ocr/recognize.test.cjs`，此独立回归使用仓库 Web 已安装依赖。
