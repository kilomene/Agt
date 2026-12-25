# Node activation through the mother gate

## Why a fresh phone waited

Three facts combined into the wait. The Firebase key was minted
by a keeper process on another machine, and the own road keeper
knew exactly one device id and one desk address, so a fresh
install with a new device id was invisible to it. The Firebase
leg itself only waited, it never asked. And every install
carried the same baked tunnel token for the same hostname, so
two nodes could never both own the public address, and a fresh
node had no address of its own for anyone to reach.

## The mother phone is the gate

The Redmi mother phone keeps its own tunnel and address and
never shares them, and the fleet gate lives inside the mother
AGT itself. There is no separate activation service, and
Cloudflare carries Tunnel and DNS only for this road. No
Cloudflare Worker, no KV, no Workers Routes and no activate
subdomain take any part in fleet activation, pairing, issuing,
registry or node traffic. That is the owner law for AGT, and
the gate was moved into the mother so the fleet road never
rides a Worker.

A joining phone reaches the gate through roads that already
exist. Its signed activation request goes to the existing
mother hostname, reaches the Cloudflare edge, rides the
existing mother tunnel in through cloudflared on the mother
phone, and lands on the mother AGT local gate endpoint,
/fleet/activate. The mother is the family trust root. She signs
one time Join fleet enrollment codes and pending approvals from
her own key, and every answer the gate gives is signed by the
mother and verified by the joining phone against the mother
fingerprint it confirmed during pairing. An invite from any
other signer is refused as the wrong mother. The mother never
activates into her own gate, so the gate gives her no hostname,
no tunnel and no Firebase key, and her own tunnel and address
stay untouched. Every Universal fleet phone joins under its own
identity and receives its own tunnel, its own subdomain and its
own Firebase key.

The fix in one paragraph

The mother gate holds the two credentials that must never ship
in an APK, the Firebase service account and the limited
Cloudflare API token, both entered in the mother Family setup
screen and stored encrypted on the mother phone only. A node
proves identity with the Ed25519 key it generated on device and
proves family membership with a one time enrollment code from
the mother, or a mother approval of its pending registration.
After approval the gate uses the Cloudflare API for management
only, to create that node own tunnel and its own subdomain DNS
record under novamail.store, and it mints that node own
Firebase key. The answer is signed by the mother and verified
on device before anything is stored. Renewal is the same signed
request to the mother gate, so the Firebase key refreshes
itself for the life of the node and no keeper on any other
machine is in the road. No step needs Phoenix by hand, and no
step needs anything deployed outside the phones.

## Identity and address

The node identity is its Ed25519 public key. The fingerprint,
the SHA256 of the raw public key, names the node in the mother
local registry, the same rule the mesh layer already speaks.
The device id stays as the job plane and presence name it
already is, bound in the registry to exactly one fingerprint,
so a different key can never claim an existing device id. The
registry, pending list, used enrollment codes, nonces and
revocation markers all live in the mother AGT local store.
Nothing about the fleet registry sits in Cloudflare storage.

The family dashboard hostname derives from the fingerprint.
The label is the letters agt plus the first twelve hex
characters of the fingerprint, joined as one label under
novamail.store. The gate checks the label is unclaimed and
lengthens it on the rare collision. Deployment slugs in the
node label shape are reserved in the app, and the domain
reconciler only deletes DNS records that point at the shared
legacy tunnel, so node records are outside its reach. The
dashboard owns the hostname, and the intake door answers only
its signed paths on the same hostname, so one address per node
carries both doors. The family dashboard address for a node is
therefore stable for the life of its key and visible in
telemetry as nodeHostname, with the fingerprint beside it.

## Roads

Activate and renew share one signed request to the mother
gate. The node signs fixed field lines naming the kind, device
id, fingerprint, public key, a fresh nonce, the timestamp,
whether it needs the tunnel token, and the hash of any
enrollment code it presents. The gate checks the signature,
that the fingerprint matches the key, that the timestamp is
inside five minutes, that the nonce was never used, and that
rate limits hold. An active node gets a fresh Firebase token
every time and its tunnel token only when it asks, so routine
renewal does not spray the long lived tunnel credential. A
fresh node with a valid enrollment code activates in one step.
A fresh node with nothing registers as pending on the mother,
receives no secrets, and polls on a minute cadence until the
mother approves it, then activates itself. Revocation is
mother signed, ends renewal at once, which ends Firebase
access inside the hour, and removes that node own tunnel
through the limited management token. Its DNS record is never
deleted by AGT. It stands until the owner personally names the
exact deletion, and the hostname claim stands marked revoked
so no other node can take that address.

Every answer is signed by the mother over fixed field lines
that include the request nonce and the hashes of the secret
values inside. The phone verifies the signature against the
mother fingerprint confirmed during pairing, checks the answer
names this node and echoes this request, checks the hostname
shape, and checks the Firebase key is present and alive. A
refused answer stores nothing.

## Credentials

The Cloudflare API token is limited to Tunnel Edit and DNS
Edit on novamail.store, nothing wider, and carries no Workers
scope of any kind. It is entered by hand in the mother Family
setup screen, stored encrypted on the mother only, and used
only for management calls that create a fleet tunnel and a
fleet DNS record. The Firebase service account is imported in
the same Family setup screen and stored encrypted on the
mother only, and the gate mints each fleet phone a short lived
Firebase custom token for its own uid from it. Where the
service account has not been imported, the mother mint road
must be configured on the mother before Firebase keys can be
issued, and activation waits in plain words until then.
Neither credential ships in the APK and neither is ever sent
to a fleet phone. A fleet phone receives only its own tunnel
token, its own hostname and its own short lived Firebase key.

## When the mother is offline

Pairing, approval, activation and Firebase renewal wait while
the mother phone is offline, because the gate is the mother
herself. A pending registration stays pending on the mother
store and a joining phone retries when she returns. Existing
fleet phones keep working in the meantime. Each one already
holds its own tunnel, its own subdomain and its own identity,
so its dashboard, deployments and local work continue without
the mother. Only the roads that need the mother wait for her
return.

## What ships where

Everything ships in the app. The phone side is the activation
package, the mother local gate endpoint, the Family setup
fields for the limited Cloudflare token and the Firebase
service account import, the settings fields for the node
tunnel, hostname, family, enrollment code, mother pin and
spent enrollment nonces, the Join fleet screens in Extension
and Settings, the runtime wiring that prefers the node tunnel
over the shared baked tunnel and applies a verified bundle in
the same moment, and telemetry that reports activation state,
node hostname and fingerprint with no secret values. Join
fleet is the primary action on a waiting phone. It shows its
code to the mother phone, the mother confirms family trust and
shows back a one time enrollment code bound to that phone, and
the joining phone compares the mother fingerprint and confirms
before anything is stored. The mother home in Join fleet also
lists pending registrations for approval. The provisioning
folder holds documentation only, provisioning/README.md, with
the credential shape and the Firebase rules the gate assumes.
There is no server code in this repo for activation and
nothing to deploy.

## Rollout, additive at every step

A mother build with no Family setup credentials keeps the gate
closed and names that in plain words, and every current road
carries the live phone exactly as before, while Join fleet
pairing and enrollment codes already work phone to phone.
Entering the limited token and importing the Firebase service
account in mother Family setup is the deliberate switch. The
mother phone does not activate and needs no enrollment code.
Fleet phones join by enrollment code or mother approval. The
keeper then retires for activated nodes, because renewal runs
through the mother gate. Nothing is removed until the new road
is proven live, per the advance only rule.

## Limits stated plainly

The gate answers only while the mother phone is awake and her
tunnel is up, so a first pairing and every Firebase renewal
depend on the mother being reachable. That is the honest price
of keeping fleet issuing inside the family and off any Worker,
and existing fleet phones are built to ride through a mother
outage on their own tunnels. Deployment hostnames still ride
the shared tunnel and the domain reconciler. Moving deployment
routes onto each node own tunnel needs a signed routes sync
with the mother gate, which is designed for but not built
here. Firebase database rules must scope each node to its own
presence subtree by uid, as provisioning/README.md states, and
the live rules were not read or changed in this work. A
reinstall mints a new key and a new device id, so it is a new
node and joins again by enrollment code or mother approval.
That is the honest shape of key based identity.
