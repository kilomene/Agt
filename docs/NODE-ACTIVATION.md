# Node self activation

## Why a fresh phone waited

Three facts combined into the wait. The Firebase key was minted
by a keeper process on another machine, and the own road keeper
knew exactly one device id and one desk address, so a fresh
install with a new device id was invisible to it. The Firebase
leg itself only waited, it never asked. And every install
carried the same baked tunnel token for the same hostname, so
two nodes could never both own the public address, and a fresh
node had no address of its own for anyone to reach.

## The mother phone stands separate

The Redmi mother phone keeps its own tunnel and address and
never shares them. Its public key and fingerprint are pinned
in issuer config as the family trust root. The mother signs
one time Join fleet enrollment codes and pending approvals
without registering as a node with the issuer, so the issuer
gives it no hostname, no tunnel and no Firebase key and
never touches its roads. Every Universal fleet phone joins
under its own identity and receives its own tunnel hostname,
its own tunnel token and its own Firebase key. An invite
from any other unregistered signer is refused as the wrong
mother.

The fix in one paragraph

An always on activation issuer holds the two credentials that
must never ship in an APK, the Firebase service account and the
Cloudflare API token. A node proves identity with the Ed25519
key it generated on device and proves family membership with a
signed invite from an active family node, or a family approval
of its pending registration, or the one time bootstrap code for
the very first node. The issuer answers with a Firebase custom
token for that node alone, that node own Cloudflare tunnel, and
that node own family dashboard hostname, in an answer signed by
the issuer and verified on device before anything is stored.
Renewal is the same signed request, so the Firebase key
refreshes itself for the life of the node and no keeper on any
other machine is in the road. No step needs Phoenix by hand.

## Identity and address

The node identity is its Ed25519 public key. The fingerprint,
the SHA-256 of the raw public key, names the node in the
registry, the same rule the mesh layer already speaks. The
device id stays as the job plane and presence name it already
is, bound in the registry to exactly one fingerprint, so a
different key can never claim an existing device id.

The family dashboard hostname derives from the fingerprint.
The label is the letter n plus the first twelve hex characters
of the fingerprint, and the hostname is that label under the
existing managed suffix, for example
agt-abcdef012345.novamail.store. The issuer checks the label
is unclaimed and lengthens it on the rare collision. Deployment
slugs in the node label shape are reserved in the app, and the
domain reconciler only deletes DNS records that point at the
shared legacy tunnel, so node records are outside its reach.
The dashboard owns the hostname, and the intake door answers
only its signed paths on the same hostname, so one address per
node carries both doors. The family dashboard address for a
node is therefore stable for the life of its key and visible in
telemetry as nodeHostname, with the fingerprint beside it.

## Roads

Activate and renew share one signed request. The node signs
fixed field lines naming the kind, device id, fingerprint,
public key, a fresh nonce, the timestamp, whether it needs the
tunnel token, and the hash of any invite it presents. The
issuer checks the signature, that the fingerprint matches the
key, that the timestamp is inside five minutes, that the nonce
was never used, and that rate limits hold. An active node gets
a fresh Firebase token every time and its tunnel token only
when it asks, so routine renewal does not spray the long lived
tunnel credential. A fresh node with a valid invite activates
in one step. A fresh node with nothing registers as pending,
receives no secrets, and polls on a minute cadence until a
family node approves it, then activates itself. The bootstrap
code works once, for the first node only, and is burned in the
registry and cleared from the phone the moment activation
lands. On the pinned mother road no bootstrap is needed at
all. Revocation is admin signed, mother included, ends
renewal at once, which ends Firebase access inside the hour,
and removes that node own tunnel. Its DNS record is never
deleted by the issuer. It stands until the owner personally
names the exact deletion, and the hostname claim stands
marked revoked so no other node can take that address.

Every answer is signed by the issuer over fixed field lines
that include the request nonce and the hashes of the secret
values inside. The phone verifies the signature with the issuer
public key baked into the build, checks the answer names this
node and echoes this request, checks the hostname shape, and
checks the Firebase key is present and alive. A refused answer
stores nothing.

## What ships where

The phone side is the activation package, the settings fields
for the node tunnel, hostname, family, invite, mother pin and
spent enrollment nonces, the Join fleet screens in Extension
and Settings, the runtime wiring that prefers the node tunnel
over the shared baked tunnel and applies a verified bundle in
the same moment, and telemetry that reports activation state,
node hostname and fingerprint with no secret values. Join
fleet is the primary action on a waiting phone. It shows its
code to the mother phone, the mother confirms family trust
and shows back a one time enrollment code bound to that
phone, and the joining phone compares the mother fingerprint
and confirms before anything is stored. The mother home in
Join fleet also lists pending registrations for approval when
the issuer is configured. The issuer side is the provisioning
folder, a pure core with socket free tests and a Cloudflare
Worker adapter that wires KV, WebCrypto and the Cloudflare
API. Deploy steps and secret names are in
provisioning/README.md.

## Rollout, additive at every step

A build with no issuer public key keeps the activation loop
dormant and every current road carries the live phone exactly
as before, while Join fleet pairing and enrollment codes
already work phone to phone and name the issuer blocker in
plain words. Deploying the issuer, pinning the mother public
identity in its config, and baking the issuer public key into
a build is the deliberate switch. The mother phone does not
activate and needs no bootstrap code. Fleet phones join by
enrollment code or mother approval. The keeper then retires
for activated nodes, because renewal no longer needs it.
Nothing is removed until the new road is proven live, per
the advance only rule.

## Limits stated plainly

The issuer is code in this repo, not a deployed service yet,
and the app build carries no issuer public key. That is the
exact remaining blocker. Deploying the Worker, creating its
KV namespace, setting ISSUER_SEED_B64,
FIREBASE_SERVICE_ACCOUNT and CF_API_TOKEN as Worker secrets,
filling CF_ACCOUNT_ID, CF_ZONE_ID, MOTHER_FINGERPRINT and
MOTHER_PUBLIC_KEY as plain vars, routing
activate.novamail.store to the Worker, and baking the issuer
public half into AgtConfig are the switch steps. They need
the owner word because they touch live Cloudflare and
Firebase accounts, and no credential for them ships in the
app. Until then a fleet phone can pair and store an
enrollment code, and its tunnel and Firebase legs wait in
plain words without borrowing the mother roads. Deployment
hostnames
still ride the shared tunnel and the domain reconciler. Moving
deployment routes onto each node own tunnel needs a signed
routes sync with the issuer, which is designed for but not
built here. Firebase database rules must scope each node to
its own presence subtree by uid, as provisioning/README.md
states, and the live rules were not read or changed in this
work. A reinstall mints a new key and a new device id, so it
is a new node and joins again by invite or approval. That is
the honest shape of key based identity.
