#!/usr/bin/env python3
"""Deploy the AGT fleet activation issuer through the owner
Cloudflare API. One scoped token in CF_DEPLOY_TOKEN env, scopes:
Account Workers Scripts Edit, Account Workers KV Storage Edit,
Account Cloudflare Tunnel Edit, Zone DNS Edit on
novamail.store, Zone Workers Routes Edit on novamail.store.
The same token value becomes the worker CF_API_TOKEN secret,
so tunnel and DNS provisioning inside the issuer ride the
exact scope the owner granted. Nothing secret prints.
Mother trust is the pinned fingerprint below only. The
mother public key is presented inside each signed invite
and trusted only when its hash equals the pin, so no key
value is copied by hand into this deploy.
Default run is dry: file checks plus token verify read.
Pass --apply to create KV, upload worker, set secrets and
attach the activate.novamail.store custom domain. No DNS
record is ever deleted by this script.
"""
import json
import os
import pathlib
import sys
import urllib.error
import urllib.request
import uuid

ACCOUNT = "532d2d352abd91af5ed5ef0cbd8a9aea"
ZONE = "1bfa194fd141b59c5dd0e7c31c064a0a"
SCRIPT = "agt-node-activation"
HOSTNAME = "activate.novamail.store"
MOTHER_FINGERPRINT = (
    "101624eb15e8cabe46c222c0622d4f0901cbee6e00cf49b28607d304a9c5b7e8"
)
HERE = pathlib.Path(__file__).resolve().parent
SECRETS = pathlib.Path.home() / "workspace/agt-phoenix/issuer-secrets"
FIREBASE_SA = (
    pathlib.Path.home()
    / "workspace/agentlink-deploy/firebase-service-account.json"
)
TOKEN = os.environ.get("CF_DEPLOY_TOKEN", "").strip()


def call(method, path, body=None, headers=None, raw=None, ctype=None):
    data = raw
    hdrs = {"Authorization": "Bearer " + TOKEN}
    if headers:
        hdrs.update(headers)
    if body is not None:
        data = json.dumps(body).encode()
        hdrs["Content-Type"] = "application/json"
    if ctype:
        hdrs["Content-Type"] = ctype
    req = urllib.request.Request(
        "https://api.cloudflare.com/client/v4" + path,
        data=data,
        headers=hdrs,
        method=method,
    )
    try:
        with urllib.request.urlopen(req, timeout=60) as res:
            return res.status, json.loads(res.read() or b"{}")
    except urllib.error.HTTPError as err:
        try:
            return err.code, json.loads(err.read() or b"{}")
        except Exception:
            return err.code, {}


def fail(step, code, payload):
    errors = payload.get("errors") or []
    detail = errors[0].get("message", "") if errors else ""
    print(f"FAIL {step} http {code} {detail[:160]}")
    sys.exit(1)



def main():
    apply = "--apply" in sys.argv
    seed_path = SECRETS / "issuer-seed.b64"
    for label, path in [
        ("issuer seed", seed_path),
        ("firebase service account", FIREBASE_SA),
        ("worker module", HERE / "src/worker.mjs"),
        ("core module", HERE / "src/core.mjs"),
    ]:
        print(label, "present" if path.exists() else "MISSING", path)
        if not path.exists():
            sys.exit(1)
    print("mother fingerprint pinned", MOTHER_FINGERPRINT[:16] + "...")
    print("mother public key presented in invite, hash checked")
    if not TOKEN:
        print("CF_DEPLOY_TOKEN env missing, dry checks only")
        print("issuer live no, blocker scoped owner token")
        return
    code, payload = call("GET", "/user/tokens/verify")
    status = (payload.get("result") or {}).get("status")
    print("token verify", code, status)
    if code != 200 or status != "active":
        fail("token verify", code, payload)
    if not apply:
        print("dry run only, pass --apply after owner approval scope")
        return
    # KV namespace, create once, reuse by title.
    code, payload = call(
        "GET", f"/accounts/{ACCOUNT}/storage/kv/namespaces?per_page=100"
    )
    if code != 200:
        fail("kv list", code, payload)
    kv_id = ""
    for ns in payload.get("result") or []:
        if ns.get("title") == "agt-activation-registry":
            kv_id = ns.get("id", "")
    if not kv_id:
        code, payload = call(
            "POST",
            f"/accounts/{ACCOUNT}/storage/kv/namespaces",
            {"title": "agt-activation-registry"},
        )
        if code not in (200, 201):
            fail("kv create", code, payload)
        kv_id = (payload.get("result") or {}).get("id", "")
    print("kv registry ready", kv_id[:8] + "...")

    # Worker upload, ES modules worker plus core.
    boundary = "agt" + uuid.uuid4().hex
    metadata = {
        "main_module": "worker.mjs",
        "compatibility_date": "2026-12-01",
        "bindings": [
            {"type": "kv_namespace", "name": "REGISTRY",
             "namespace_id": kv_id},
            {"type": "plain_text", "name": "CF_ACCOUNT_ID",
             "text": ACCOUNT},
            {"type": "plain_text", "name": "CF_ZONE_ID",
             "text": ZONE},
            {"type": "plain_text", "name": "MOTHER_FINGERPRINT",
             "text": MOTHER_FINGERPRINT},
        ],
    }
    parts = []

    def part(name, filename, ctype, data):
        head = (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="{name}"'
        )
        if filename:
            head += f'; filename="{filename}"'
        head += f"\r\nContent-Type: {ctype}\r\n\r\n"
        parts.append(head.encode() + data + b"\r\n")

    part("metadata", None, "application/json",
         json.dumps(metadata).encode())
    part("worker.mjs", "worker.mjs", "application/javascript+module",
         (HERE / "src/worker.mjs").read_bytes())
    part("core.mjs", "core.mjs", "application/javascript+module",
         (HERE / "src/core.mjs").read_bytes())
    raw = b"".join(parts) + f"--{boundary}--\r\n".encode()
    code, payload = call(
        "PUT",
        f"/accounts/{ACCOUNT}/workers/scripts/{SCRIPT}",
        raw=raw,
        ctype=f"multipart/form-data; boundary={boundary}",
    )
    if code not in (200, 201):
        fail("worker upload", code, payload)
    print("worker uploaded", SCRIPT)

    # Secrets, values read from mode 600 files and the token env,
    # never printed.
    secrets = {
        "ISSUER_SEED_B64": seed_path.read_text().strip(),
        "FIREBASE_SERVICE_ACCOUNT": FIREBASE_SA.read_text().strip(),
        "CF_API_TOKEN": TOKEN,
    }
    for name, value in secrets.items():
        code, payload = call(
            "PUT",
            f"/accounts/{ACCOUNT}/workers/scripts/{SCRIPT}/secrets",
            {"name": name, "text": value, "type": "secret_text"},
        )
        if code not in (200, 201):
            fail("secret " + name, code, payload)
        print("secret set", name)

    # Custom domain attach creates the activation DNS record.
    # Existing attachment answers conflict, treated as ready.
    code, payload = call(
        "PUT",
        f"/accounts/{ACCOUNT}/workers/domains",
        {"hostname": HOSTNAME, "service": SCRIPT,
         "zone_id": ZONE, "environment": "production"},
    )
    if code in (200, 201):
        print("custom domain attached", HOSTNAME)
    elif code == 409:
        print("custom domain already attached", HOSTNAME)
    else:
        fail("custom domain", code, payload)

    req = urllib.request.Request(f"https://{HOSTNAME}/healthz")
    try:
        with urllib.request.urlopen(req, timeout=30) as res:
            print("healthz", res.status, res.read()[:120])
    except Exception as err:
        print("healthz not answering yet", type(err).__name__,
              "DNS and certificate may still be settling")
    print("issuer deploy applied, delete local seed copy after")
    print("health proof and secret list readback")


if __name__ == "__main__":
    main()
