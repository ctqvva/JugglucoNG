#!/usr/bin/env python3
"""Choose the CI tier from the exact PR test merge checkout."""

import os
import re
import subprocess
import sys


ROOT_DOCS = {"README.md", "AGENTS.md", "PRODUCT.md", "DESIGN.md"}
JVM_OR_RESOURCES = re.compile(
    r"Common/src/((main|mobile|wear)/(java/.+\.(kt|java)|res/.+\.xml)"
    r"|(test|testMobile|testWear)/java/.+\.(kt|java))"
)


def is_documentation(path):
    return path in ROOT_DOCS or (path.startswith("docs/") and path.endswith(".md"))


def ci_tier(base_sha, head_sha, draft):
    try:
        parents = subprocess.check_output(["git", "show", "-s", "--format=%P", "HEAD"], text=True)
        if parents.split() != [base_sha, head_sha]:
            return "full"
        # Compare base to the tested tree. Disabling rename detection checks
        # both paths of moves, including moves from code into documentation.
        diff = subprocess.check_output([
            "git", "diff", "--raw", "--no-renames", "--no-ext-diff",
            "--ignore-submodules=none", "-z", "HEAD^1", "HEAD", "--",
        ])
    except subprocess.CalledProcessError:
        return "full"

    paths = []
    entries = diff.split(b"\0")
    if entries[-1] or len(entries) % 2 == 0:
        return "full"
    for metadata, path in zip(entries[:-1:2], entries[1::2]):
        old_mode, new_mode, *_ = metadata.removeprefix(b":").split()
        if {old_mode, new_mode} - {b"000000", b"100644"}:
            return "full"
        paths.append(os.fsdecode(path))

    if paths and all(is_documentation(path) for path in paths):
        return "docs"
    if draft and paths and all(is_documentation(path) or JVM_OR_RESOURCES.fullmatch(path) for path in paths):
        return "draft"
    return "full"


if __name__ == "__main__":
    print(ci_tier(sys.argv[1], sys.argv[2], sys.argv[3] == "true"))
