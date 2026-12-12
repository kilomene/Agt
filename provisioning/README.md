# AGT node activation issuer

The always on service that registers a fresh AGT node, mints
its Firebase key, and provisions its own Cloudflare tunnel and
family dashboard hostname. Design record: docs/NODE-ACTIVATION.md
in the repo root.

## Layout

src/core.mjs is the whole decision surface, pure of transport,
with storage, cryptography, tunnel provisioning and Firebase
minting injected as adapters. test/core.test.mjs proves it with
socket free tests and real Ed25519 signatures. src/worker.mjs
is the Cloudflare Worker adapter that wires KV, WebCrypto and
the Cloudflare API.

Run the tests with node --test test/core.test.mjs. No network,
no sockets, no secrets.

## Secrets and vars

Worker secrets, set with wrangler secret put, never committed:

ISSUER_SEED_B64 is the Ed25519 seed, base64, 32 bytes. Generate
it once, keep it only in the Worker secret store, and bake the
matching raw public key, base64, into AgtConfig
ACTIVATION_ISSUER_PUBLIC_KEY in the app build. That bake is the
switch that turns self activation on.

FIREBASE_SERVICE_ACCOUNT is the Firebase service account JSON,
whole, the same account the keeper mints with today. Moving it
here is what retires the keeper.

CF_API_TOKEN is a Cloudflare API token scoped to tunnel edit on
the account and DNS edit on the novamail.store zone, nothing
wider.

BOOTSTRAP_HASH is the SHA-256 hex of a one time code the owner
chooses. The first node presents the code once, becomes family
admin, and the code is burned in the registry. Rotate or delete
the secret after bootstrap for cleanliness. The burn stands
either way.

Plain vars: CF_ACCOUNT_ID and CF_ZONE_ID. One KV namespace
bound as REGISTRY holds the node registry, pending list, used
invites, nonces and rate counters.

## Deploy shape

Copy wrangler.toml.example to wrangler.toml, fill the account
and KV ids, set the secrets, deploy, and route
activate.novamail.store to the Worker. That hostname sits
outside the managed deployment suffix on purpose, so the domain
reconciler never touches it. Check GET /healthz answers, then
bake the issuer public key into the app build and activate the
first node with the bootstrap code. Every later node joins by
signed invite or family approval, with no manual step on any
other machine.

## Firebase rules the issuer assumes

Custom tokens carry uid equal to the device id and claims agt,
family and node fingerprint. Realtime Database rules should
scope each node to its own subtree, in this shape:

{
  "rules": {
    "agt": {
      "hosts": {
        "$uid": {
          ".read": "auth != null && auth.uid === $uid",
          ".write": "auth != null && auth.uid === $uid"
        }
      }
    }
  }
}

Wake, alert and feature pointer writes by Phoenix need their
own rule path or an admin road. Read the live rules before
changing them. This repo does not change live rules.

## Security notes

Nothing secret ships in the APK. The app carries the issuer
public key only, so extracting the APK yields no credential
that can mint Firebase keys or create tunnels. Requests are
signed by the node key with a fresh nonce and a five minute
timestamp window, and nonces are remembered, so captured
requests cannot replay. Answers are issuer signed with the
secret values bound by hash, and the phone verifies before
storing. Unknown nodes get a pending registration and no
secrets. Invites live at most one hour and burn after one use.
Rate limits guard both address and fingerprint. Revocation
ends renewal at once and tears down tunnel and DNS. Token
values are never logged on either side.
