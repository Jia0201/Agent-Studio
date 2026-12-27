"""这个进程只允许位于 gVisor 容器内部；宿主执行器不会调用 runpy。"""

import json
import os
import runpy
import sys
from pathlib import Path

envelope = json.loads(os.environ.pop("STUDIO_JOB", None) or sys.stdin.readline(131072))
entry = (Path("/skill") / envelope["entrypoint"]).resolve()
if not entry.is_relative_to("/skill") or entry.suffix != ".py":
    raise RuntimeError("SCRIPT_ENTRYPOINT_INVALID")
sys.path[:0] = ["/opt/studio", "/skill"]
sys.argv = [str(entry)]
context = {"STUDIO_INPUT": envelope["input"]}
if "attachments" in envelope:
    context["STUDIO_ATTACHMENTS"] = envelope["attachments"]
runpy.run_path(str(entry), run_name="__main__", init_globals=context)
