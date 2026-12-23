#!/usr/bin/env python3
"""Add the Packages feature to a base FeatureHost spec body.

Reads a base body JSON, removes any older packages feature,
appends packages/spec/packages-feature.json, bumps specVersion
by one, stamps issuedAt and deviceId, and writes the new body.
Nothing else in the shell, screens, tabs or features changes,
so the diff against the base is exactly one feature.
"""
import argparse
import json
import os
import sys
import time

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--device", required=True)
    parser.add_argument("--version", type=int, default=0)
    args = parser.parse_args()
    body = json.load(open(args.base, encoding="utf-8"))
    if "body" in body and isinstance(body["body"], dict):
        body = body["body"]
    feature = json.load(
        open(os.path.join(ROOT, "packages", "spec", "packages-feature.json"),
             encoding="utf-8")
    )
    features = [f for f in body.get("features", []) if f.get("id") != "packages"]
    features.append(feature)
    body["features"] = features
    body["disabled"] = [d for d in body.get("disabled", []) if d != "packages"]
    body["specVersion"] = args.version or (int(body.get("specVersion", 0)) + 1)
    body["deviceId"] = args.device
    body["issuedAt"] = int(time.time())
    body.pop("rollbackOf", None)
    with open(args.out, "w", encoding="utf-8") as handle:
        json.dump(body, handle, indent=1, sort_keys=True)
    print("spec version %d features %s" % (
        body["specVersion"], [f.get("id") for f in features]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
