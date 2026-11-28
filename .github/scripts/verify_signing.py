#!/usr/bin/env python3
"""Compare an APK signer certificate fingerprint against the pinned
expected identity for the stable AGT signing key.

Usage:
    verify_signing.py <apksigner-print-certs-output-file> <expected-sha256>

The expected fingerprint is the SHA-256 of the signing certificate,
as printed by `apksigner verify --print-certs`. Comparison ignores
case, colons and whitespace. Exit code 0 means the signer matches;
1 means mismatch or no signer fingerprint found. The script prints
only fingerprints, never key material.
"""
import re
import sys


def normalize(value: str) -> str:
    return re.sub(r"[^0-9a-fA-F]", "", value).lower()


def extract_fingerprint(apksigner_output: str):
    match = re.search(
        r"certificate SHA-256 digest:\s*([0-9a-fA-F: ]+)", apksigner_output
    )
    if not match:
        return None
    return normalize(match.group(1))


def main() -> int:
    if len(sys.argv) != 3:
        print("usage: verify_signing.py <certs-file> <expected-sha256>")
        return 2
    with open(sys.argv[1], "r", encoding="utf-8", errors="replace") as f:
        output = f.read()
    expected = normalize(sys.argv[2])
    actual = extract_fingerprint(output)
    if actual is None:
        print("signing check FAILED: no signer certificate fingerprint found")
        return 1
    print(f"signer certificate SHA-256: {actual}")
    print(f"expected certificate SHA-256: {expected}")
    if actual != expected:
        print("signing check FAILED: signer does not match the pinned identity")
        return 1
    print("signing check OK: signer matches the pinned identity")
    return 0


if __name__ == "__main__":
    sys.exit(main())
