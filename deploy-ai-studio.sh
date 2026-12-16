#!/usr/bin/env bash
set -Eeuo pipefail
printf '%s\n' 'LEGACY_DEPLOYMENT_DISABLED: 原部署入口已停用。' '新仓库根与应用目录已分离；请阅读 studio-deploy/README.md。历史脚本可从 Git 历史读取。' >&2
exit 64
