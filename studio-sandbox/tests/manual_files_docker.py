"""Explicit loopback verification of an approved script image. Only synthetic input is used."""

import asyncio
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import sys

import httpx

from test_sandbox import specification
from test_sandbox_files import ROUTE, attachment, file


SCRIPT = b"""
import os
from pathlib import Path
from studio_egress import save_artifact

assert len(STUDIO_ATTACHMENTS) == 2
for meta in STUDIO_ATTACHMENTS:
    path = Path(meta['path'])
    assert path.parent == Path('/attachments') and path.name != meta['name']
    assert os.statvfs(path).f_flag & os.ST_RDONLY
    assert path.is_file() and not path.is_symlink()
    assert len(path.read_bytes()) == meta['size']
save_artifact('demo.bin', Path(STUDIO_ATTACHMENTS[0]['path']).read_bytes()[::-1])
save_artifact('empty.bin', b'')
print('done')
"""


def payload(image, script=SCRIPT):
    spec = specification()
    entry = spec["files"][0]
    entry["contentBase64"] = base64.b64encode(script).decode()
    entry["sha256"] = hashlib.sha256(script).hexdigest()
    inventory = [{"path": entry["path"], "sha256": entry["sha256"]}]
    spec["packageHash"] = hashlib.sha256(json.dumps(inventory, separators=(",", ":")).encode()).hexdigest()
    return dict(spec, image=image, collectArtifacts=True, attachments=[attachment("附件.txt"), attachment("空", b"")])


async def run():
    private = Path(sys.argv[1])
    if (private.is_symlink() or not private.is_file() or private.stat().st_uid != os.getuid()
            or private.stat().st_mode & 0o077):
        raise ValueError()
    env = dict(line.split("=", 1) for line in private.read_text().splitlines())
    image = env["SKILL_SANDBOX_APPROVED_IMAGES"]
    if (not re.fullmatch(r"sha256:[0-9a-f]{64}", image) or env["STUDIO_ENV"] not in {"development", "test"}
            or env["STUDIO_SESSION_SANDBOX_LOCAL_DOCKER"] != "true" or env["UVICORN_HOST"] != "127.0.0.1"):
        raise ValueError()
    async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{int(env['UVICORN_PORT'])}",
            timeout=90, trust_env=False, follow_redirects=False,
            headers={"Authorization": "Bearer " + env["SKILL_SANDBOX_AUTH_KEY"], "X-Required-Runtime": "runc"}) as client:
        result = await client.post(ROUTE, json=payload(image))
        if (result.status_code != 200 or result.headers.get("X-Sandbox-Runtime") != "runc"
                or result.json() != {"status":"succeeded", "exitCode":0, "stdout":"done\n",
                                     "artifacts":[file("demo.bin", b"cba"), file("empty.bin", b"")]}):
            raise ValueError()
        invalid = payload(image, SCRIPT + b"\nsave_artifact('../invalid', b'test')\n")
        if (await client.post(ROUTE, json=invalid)).status_code != 502:
            raise ValueError()
        print("read-only attachments, binary artifacts and atomic rejection passed")


if __name__ == "__main__":
    try:
        asyncio.run(run())
    except Exception:
        raise SystemExit("SANDBOX_FILE_VERIFICATION_FAILED") from None
