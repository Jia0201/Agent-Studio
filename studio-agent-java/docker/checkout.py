"""Materialize the reviewed AgentScope release and patches for the image build."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys


def checkout(manifest, target):
    lock = json.loads(manifest.read_text())
    subprocess.run(["git", "init", "--quiet", target], check=True)

    def git(*args):
        return subprocess.check_output(["git", "-C", target, *args], text=True).strip()

    git("fetch", "--depth=1", lock["upstream"], "refs/tags/" + lock["tag"])
    git("checkout", "--detach", "FETCH_HEAD")
    if git("rev-parse", "HEAD") != lock["commit"]:
        raise ValueError("AgentScope tag differs from components.lock.json")
    for item in lock["patches"]:
        patch = manifest.parent / item["file"]
        if hashlib.sha256(patch.read_bytes()).hexdigest() != item["sha256"]:
            raise ValueError("Unexpected patch digest: " + item["file"])
        git("apply", str(patch))


if __name__ == "__main__":
    checkout(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve())
