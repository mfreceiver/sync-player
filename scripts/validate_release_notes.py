#!/usr/bin/env python3
"""Reject empty or placeholder-only release notes before a release build."""
import re
import sys
from pathlib import Path

text = Path(sys.argv[1]).read_text(encoding="utf-8")
text = re.sub(r"<!--.*?-->", "", text, flags=re.DOTALL)
lines = []
for line in text.splitlines():
    line = line.strip()
    if not line or line.startswith("#"):
        continue
    line = re.sub(r"^[\s>*+\-\d.)_`~]+|[\s*_`~]+$", "", line).strip()
    if line and not re.fullmatch(r"(?:TODO|TBD|待填写|待补充|占位|暂无)[\s.。!！:：-]*", line, re.I):
        lines.append(line)
sys.exit(0 if lines else 1)
