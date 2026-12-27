"""Generate a reviewed policy candidate. Never modify the live deployment or trust local tags."""
import argparse
import json
import os
import re
from pathlib import Path
from uuid import UUID, NAMESPACE_URL, uuid5

LANGUAGES = ("python", "node", "java", "shell")


def prepare(policy: dict, images: dict[str, str], local: bool) -> dict:
    template = next(p for p in policy["policies"] if p["id"] == policy["defaultSandboxPolicyId"])
    if template["network"]["mode"] != "deny" or template["network"]["allowedHosts"]:
        raise ValueError("The template must be an offline environment")
    result = {**policy, "policies": list(policy["policies"]), "languagePolicies": {}}
    result.setdefault("maxScriptMode", "auto")
    for lang, image in images.items():
        if lang not in LANGUAGES or not re.fullmatch(
            ("" if local else r"[A-Za-z0-9./:_-]+@") + "sha256:[0-9a-f]{64}", image
        ):
            raise ValueError("Use one pinned image digest per language")
        key = str(uuid5(NAMESPACE_URL, f"studio/program/{UUID(template['id'])}/{lang}/{image}"))
        record = {**template, "id": key, "name": "Offline " + lang, "image": image,
                  "network": {**template["network"], "maxRequests": 0}}
        old = next((p for p in result["policies"] if p["id"] == key), None)
        if old is None:
            result["policies"].append(record)
        elif record != old:
            raise ValueError("Existing policy version conflict")
        result["languagePolicies"][lang] = key
    if len(set(images.values())) != len(images):
        raise ValueError("Each runtime requires its own image")
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("current", type=Path)
    parser.add_argument("candidate", type=Path)
    parser.add_argument("--local", action="store_true")
    for lang in LANGUAGES:
        parser.add_argument("--" + lang, required=True)
    args = parser.parse_args()
    candidate = prepare(json.loads(args.current.read_text()), {k: vars(args)[k] for k in LANGUAGES}, args.local)
    fd = os.open(args.candidate, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as out:
        json.dump(candidate, out, indent=2, ensure_ascii=False)
