#!/usr/bin/env python3
"""Validate AGT catalog queue ledger.

Queue entries are not catalog claims. A name becomes catalog only
when packages/defs/<name>.json exists and the signed index carries
it. Failed recipes stay in the ledger with exact blocker text.
"""
import json
import os
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
QUEUE = os.path.join(ROOT, "packages/catalog-queue.json")
DEFS = os.path.join(ROOT, "packages/defs")
UNAVAILABLE = {"openssh", "dropbear"}


def main():
    data = json.load(open(QUEUE, encoding="utf-8"))
    queue = data.get("queue") or []
    names = [item.get("name") for item in queue]
    errors = []
    if len(names) != len(set(names)):
        errors.append("duplicate queue names")
    defs = {name[:-5] for name in os.listdir(DEFS) if name.endswith(".json")}
    known = set(names) | defs
    for item in queue:
        name = item.get("name")
        status = item.get("status")
        if name in UNAVAILABLE:
            errors.append(name + " is unavailable in this build and must not be queued")
        if status not in ("queued", "building", "catalog", "failed", "blocked"):
            errors.append(name + " has bad status " + str(status))
        if status == "catalog" and name not in defs:
            errors.append(name + " marked catalog without package definition")
        if status in ("failed", "blocked") and not item.get("blocker"):
            errors.append(name + " failed or blocked without exact blocker")
        for dep in item.get("depends") or []:
            if dep not in known:
                errors.append(name + " depends on unknown " + dep)
    unavailable = {item.get("name") for item in data.get("unavailable") or []}
    if "openssh" not in unavailable:
        errors.append("openssh unavailable exclusion missing")
    counts = {}
    for item in queue:
        counts[item["status"]] = counts.get(item["status"], 0) + 1
    print("catalog queue total %d counts %s defs %d" % (len(queue), counts, len(defs)))
    if errors:
        for error in errors:
            print("ERROR " + error)
        return 1
    print("catalog queue valid")
    return 0


if __name__ == "__main__":
    sys.exit(main())
