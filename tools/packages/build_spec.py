#!/usr/bin/env python3
"""Place the Packages section inside the APK Extension screen.

Reads a base FeatureHost spec body, expands the packages feature,
inserts the same nodes as one open Packages collapsible inside the
existing Extension screen after Library and before Display when
that current shape is present, otherwise before Server experience,
bumps specVersion by one, stamps issuedAt and deviceId, and writes
the new body.

Every existing tab, screen node and feature stays in place and in
order. The only structural change is the Packages section expansion:
the packages feature nodes plus one collapsible node and one divider
inside Extension. Rebuilding from a body that already carries the
section replaces that collapsible instead of stacking another one.
Rollback is a higher spec version carrying the older body.
"""
import argparse
import copy
import json
import os
import sys
import time

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))


def is_packages_section(node):
    return (
        isinstance(node, dict)
        and node.get("type") == "collapsible"
        and node.get("title") == "Packages"
    )


def place_in_extension(body, feature):
    screens = body.get("shell", {}).get("screens", [])
    extension = None
    for screen in screens:
        if screen.get("id") == "extension":
            extension = screen
            break
    if extension is None:
        raise SystemExit("base spec has no Extension screen")

    nodes = extension.get("nodes", [])
    cleaned = []
    index = 0
    while index < len(nodes):
        node = nodes[index]
        if is_packages_section(node):
            # Drop the divider this builder placed after the section.
            if index + 1 < len(nodes) and nodes[index + 1].get("type") == "divider":
                index += 1
            index += 1
            continue
        cleaned.append(node)
        index += 1

    section = {
        "type": "collapsible",
        "title": "Packages",
        "open": True,
        "children": copy.deepcopy(feature["nodes"]),
    }
    insert_at = len(cleaned)
    for anchor in ("Display", "Server experience"):
        found = None
        for index, node in enumerate(cleaned):
            if node.get("type") == "section" and node.get("title") == anchor:
                found = index
                break
        if found is not None:
            insert_at = found
            break
    cleaned[insert_at:insert_at] = [section, {"type": "divider"}]
    extension["nodes"] = cleaned
    return len(cleaned)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--device", required=True)
    parser.add_argument("--version", type=int, default=0)
    args = parser.parse_args()

    with open(args.base, encoding="utf-8") as handle:
        body = json.load(handle)
    if "body" in body and isinstance(body["body"], dict):
        body = body["body"]
    feature_path = os.path.join(
        ROOT, "packages", "spec", "packages-feature.json")
    with open(feature_path, encoding="utf-8") as handle:
        feature = json.load(handle)

    features = [item for item in body.get("features", [])
                if item.get("id") != "packages"]
    features.append(feature)
    body["features"] = features
    body["disabled"] = [item for item in body.get("disabled", [])
                        if item != "packages"]
    extension_nodes = place_in_extension(body, feature)
    body["specVersion"] = args.version or (int(body.get("specVersion", 0)) + 1)
    body["deviceId"] = args.device
    body["issuedAt"] = int(time.time())
    body.pop("rollbackOf", None)
    with open(args.out, "w", encoding="utf-8") as handle:
        json.dump(body, handle, indent=1, sort_keys=True)
        handle.write("\n")
    print("spec version %d features %s extension nodes %d" % (
        body["specVersion"], [item.get("id") for item in features],
        extension_nodes))
    return 0


if __name__ == "__main__":
    sys.exit(main())
