#!/usr/bin/env python3
"""Check executable bits in the Git index, even on Windows filesystems."""

import os
import subprocess
import sys

# Narrow the blob reads to files containing a possible shebang on any line.
matches = subprocess.run(
    ["git", "grep", "--cached", "-alz", "^#!"], stdout=subprocess.PIPE
)
if matches.returncode == 1:
    sys.exit(0)
matches.check_returncode()
candidates = set(matches.stdout.split(b"\0"))

failed = False
entries = subprocess.check_output(["git", "ls-files", "--stage", "-z"])
for entry in entries.split(b"\0"):
    if not entry.startswith(b"100644 "):
        continue
    metadata, path = entry.split(b"\t", 1)
    if path not in candidates:
        continue
    blob = metadata.split()[1].decode("ascii")
    if subprocess.check_output(["git", "cat-file", "blob", blob]).startswith(b"#!"):
        print(f"Missing executable bit: {os.fsdecode(path)}", file=sys.stderr)
        failed = True

sys.exit(1 if failed else 0)
