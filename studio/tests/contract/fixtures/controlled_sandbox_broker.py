"""跨语言 HTTP 合同测试专用：代替唯一不可在 macOS 运行的 runsc 引擎。

正式 broker、FastAPI、认证与 control-plane HTTP 全部真实运行。
此证据不是 Linux 脚本隔离或 MySQL 持久化验收。
"""

import base64
import hashlib
import json
import sys

from fastapi.testclient import TestClient
from studio_sandbox.app import create_app
from studio_sandbox.executor import GVisorExecutor


async def controlled_execute(self, spec, report, save_artifact):
    await report({"type": "script.started", "runtime": "runsc", "network": "none",
        "resourceVersionId": str(spec.resource_version_id), "packageHash": spec.package_hash,
        "environmentVersionId": str(spec.environment_version_id)})
    value = b"controlled-output-not-host-script"
    artifact = await save_artifact({"outputKey": "result.txt", "contentBase64": base64.b64encode(value).decode(),
        "sha256": hashlib.sha256(value).hexdigest()})
    await report({"type": "artifact.saved", "assetId": artifact["assetId"], "outputKey": "result.txt", "bytes": len(value)})
    await report({"type": "script.completed", "status": "succeeded", "exitCode": 0})
    return {"status": "succeeded", "exitCode": 0, "stdout": "合同执行完成", "stderr": ""}


GVisorExecutor.execute = controlled_execute
payload = json.loads(sys.stdin.readline())
with TestClient(create_app()) as client:
    response = client.post('/internal/sandbox/execute', json=payload["request"], headers=payload["headers"])
    print(json.dumps({"statusCode": response.status_code, "body": response.json()}, ensure_ascii=False))
