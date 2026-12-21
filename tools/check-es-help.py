#!/usr/bin/env python3
"""Report Spanish help pages (values-es/html.xml) that are missing or older than their English source.

tools/es-help-sources.txt holds the sha256 of each English page the Spanish one was translated from.
  python3 tools/check-es-help.py           # list missing / stale pages, exit 1 if any
  python3 tools/check-es-help.py --update  # after re-translating, record the current English pages
"""
import hashlib, re, sys
from pathlib import Path

root = Path(__file__).resolve().parent.parent
manifest = root / 'tools/es-help-sources.txt'
string = re.compile(r'<string name="(\w+)"[^>]*>(.*?)</string>', re.S)


def pages(path):
    return {k: v for k, v in string.findall(path.read_text()) if re.sub(r'<[^>]+>|<!\[CDATA\[|\]\]>', '', v).strip()}


current, spanish = {}, {}
for flavor in ('mobile', 'wear'):
    res = root / f'Common/src/{flavor}/res'
    for key, body in pages(res / 'values/html.xml').items():
        current[f'{flavor}/{key}'] = hashlib.sha256(body.encode()).hexdigest()
    spanish.update({f'{flavor}/{k}': 1 for k in pages(res / 'values-es/html.xml')})

if '--update' in sys.argv:
    manifest.write_text(''.join(f'{k} {h}\n' for k, h in sorted(current.items()) if k in spanish))
    sys.exit(0)

recorded = dict(line.split() for line in manifest.read_text().splitlines() if line.strip())
missing = sorted(k for k in current if k not in spanish)
stale = sorted(k for k in current if k in spanish and recorded.get(k) != current[k])
for k in missing:
    print('missing', k)
for k in stale:
    print('stale  ', k)
sys.exit(1 if missing or stale else 0)
