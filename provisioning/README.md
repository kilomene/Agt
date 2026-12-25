# AGT fleet activation, mother local gate

Fleet activation lives inside the mother AGT. There is no
separate activation service to deploy, and this folder holds
documentation only. The protocol and its tests live in the app,
in the Kotlin activation package.

Cloudflare carries Tunnel and DNS only for AGT fleet work. No
Cloudflare Worker, no KV, no Workers Routes and no activate
subdomain take any part in fleet activation, pairing, issuing,
registry or node traffic. That ban is the owner law for this
road, and nothing here may be rebuilt on a Worker.

## The road a joining phone takes

1. The fleet phone sends its signed activation request to the
   existing mother hostname. The request reaches the Cloudflare
   edge through the existing mother tunnel, cloudflared on the
   mother phone carries it in, and the mother AGT answers it at
   its local gate endpoint, /fleet/activate. The gate is a local
   endpoint inside the mother app, reached only through the
   mother tunnel that already exists. No new public hostname is
   created for activation.
2. The mother proves family membership before anything is
   issued: a one time enrollment code from the Join fleet scan,
   bound to the joining phone, or a pending registration the
   mother approves in Join fleet. The request itself is signed
   by the joining node Ed25519 key, carries a fresh nonce and a
   timestamp inside a five minute window, and nonces are
   remembered on the mother so a captured request cannot replay.
3. After mother approval, and only then, the mother gate uses
   the Cloudflare API for management only: it creates that fleet
   phone its own tunnel and its own subdomain DNS record under
   novamail.store, and it mints that phone its own Firebase key.
   The answer back to the fleet phone is signed by the mother,
   echoes the request nonce, and binds the secret values by
   hash, and the fleet phone verifies the mother fingerprint it
   confirmed during pairing before it stores anything.
4. From that moment the fleet phone stands on its own. It runs
   its own cloudflared with its own tunnel token, answers on
   its own subdomain, and renews its Firebase key through the
   mother gate with the same signed request. No step shares the
   mother tunnel, the mother tunnel token or the mother
   subdomain, and the mother own roads stay untouched.

The node registry, pending list, used enrollment codes, nonces
and revocation markers live in the mother AGT local store.
Nothing about the fleet registry sits in Cloudflare storage.

## Credentials, and where they live

The Cloudflare API token is a limited token with Tunnel Edit
and DNS Edit on novamail.store and nothing wider. It is entered
by hand in the mother Family setup screen and stored encrypted
on the mother phone only. It never ships in the APK, it is
never sent to a fleet phone, and it is used only for management
calls that create a fleet tunnel and a fleet DNS record. It
carries no Workers scope of any kind.

The Firebase service account is imported in the mother Family
setup screen and stored encrypted on the mother phone only, and
the mother gate mints each fleet phone a short lived Firebase
custom token for its own uid from it. Where the service account
has not been imported, the mother mint road must be configured
on the mother before Firebase keys can be issued, and activation
waits in plain words until then. The service account never
ships in the APK and is never sent to a fleet phone. A fleet
phone receives only its own short lived Firebase key.

Nothing secret ships in the APK. Extracting the APK yields no
credential that can mint Firebase keys or create tunnels.

## Revocation and DNS

Revocation is mother signed. It ends renewal at once, which
ends Firebase access inside the hour, and it removes that node
own tunnel through the same limited management token. Its DNS
record is never deleted by AGT. The record stands, and the
hostname claim stands marked revoked so no other node can take
that address. A DNS record comes out only when the owner
personally names the exact deletion, outside this system.
Joining likewise creates only the joining node own record and
never overwrites a record pointing elsewhere.

## When the mother is offline

Pairing, approval, activation and Firebase renewal wait while
the mother phone is offline, because the gate is the mother
itself. A pending registration stays pending and a joining
phone retries when the mother returns. Existing fleet phones
keep working in the meantime: each one already holds its own
tunnel, its own subdomain and its own identity, so its
dashboard, deployments and local work continue without the
mother. Only the roads that need the mother, a new pairing, a
new approval and a Firebase key renewal, wait for her return.

## Firebase rules the gate assumes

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

## Setup shape

There is nothing to deploy. On the mother phone, open Family
setup, enter the limited Cloudflare token, import the Firebase
service account, and confirm the mother fingerprint shown
there. A fleet phone then joins from Join fleet: the mother
scans its code, confirms family trust, shows back the one time
enrollment code, and the fleet phone scans and confirms it, or
the fleet phone registers as pending and waits for mother
approval. Token values are never logged on either side.

Design record: docs/NODE-ACTIVATION.md in the repo root.
