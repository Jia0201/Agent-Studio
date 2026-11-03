#!/usr/bin/env python3
"""Read only this slice's logs with its generated credentials redacted."""
import argparse
import json
from pathlib import Path
import urllib.parse
import re

root = Path(__file__).resolve().parents[1] / '.local/v2-runtime'
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('service', choices=['platform','control','data','scheduler','gateway','mcp'])
parser.add_argument('--lines', type=int, default=60)
args = parser.parse_args()
secrets = []
for name in ['connections.json','service-identity.json']:
    path = root / name
    if path.exists():
        values = json.loads(path.read_text())
        for key, value in values.items():
            if any(word in key.lower() for word in ['password','token','jwt','internal','vault']):
                secrets.extend([value, urllib.parse.quote(value,safe='')])
text = '\n'.join((root / f'{args.service}.log').read_text(errors='replace').splitlines()[-args.lines:])
for secret in secrets:
    if secret: text = text.replace(secret, '[REDACTED]')
text = re.sub(r'(?im)(\b(?:password|token|secret)\s*[:=]\s*)[^\s,;]+', r'\1[REDACTED]', text)
print(text)
