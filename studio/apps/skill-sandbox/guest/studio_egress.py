"""仅供沙箱内脚本使用的受控 HTTP SDK；标准 requests/urllib 没有直接外网。"""

import base64
import hashlib
import json
import sys
import threading

_lock = threading.Lock()
_counter = 0


def _exchange(value):
    global _counter
    with _lock:
        _counter += 1
        request_id = str(_counter)
        sys.__stdout__.write("\x1eSTUDIO:" + json.dumps({"id": request_id, **value}) + "\n")
        sys.__stdout__.flush()
        line = sys.__stdin__.readline(1500000)
        response = json.loads(line)
        if response.get("id") != request_id or "error" in response:
            raise RuntimeError(response.get("error", "EGRESS_RESPONSE_MISMATCH"))
        return response


def request(url, method="GET"):
    response = _exchange({"url": url, "method": method})
    return {**response, "body": base64.b64decode(response["bodyBase64"])}


def save_artifact(name, data):
    """显式上传本次脚本产物；平台校验摘要/配额/运行身份，返回私有资产 ID。"""
    if not isinstance(data, bytes) or len(data) > 1024 * 1024:
        raise ValueError("产物必须是最多 1MiB 的 bytes")
    return _exchange({"outputKey": name, "contentBase64": base64.b64encode(data).decode(),
        "sha256": hashlib.sha256(data).hexdigest()})
