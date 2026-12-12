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

## The fix in one paragraph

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
nabcdef012345-agt.novamail.store. The issuer checks the label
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
lands. Revocation is admin signed, ends renewal at once, which
ends Firebase access inside the hour, and tears down the tunnel
and DNS so the dashboard address dies with the membership.

Every answer is signed by the issuer over fixed field lines
that include the request nonce and the hashes of the secret
values inside. The phone verifies the signature with the issuer
public key baked into the build, checks the answer names this
node and echoes this request, checks the hostname shape, and
checks the Firebase key is present and alive. A refused answer
stores nothing.

## What ships where

The phone side is the activation package, the settings fields
for the node tunnel, hostname, family and invite, the runtime
wiring that prefers the node tunnel over the shared baked
tunnel and applies a verified bundle in the same moment, and
telemetry that reports activation state, node hostname and
fingerprint with no secret values. The issuer side is the
provisioning folder, a pure core with socket free tests and a
Cloudflare Worker adapter that wires KV, WebCrypto and the
Cloudflare API. Deploy steps and secret names are in
provisioning/README.md.

## Rollout, additive at every step

A build with no issuer public key keeps the activation loop
dormant and every current road carries the live phone exactly
as before. Deploying the issuer and baking its public key is
the deliberate switch. The first node bootstraps or the current
phone activates with the bootstrap code and becomes family
admin, keeping its legacy address as fallback until its node
tunnel proves itself. Later phones join by invite or approval.
The keeper then retires for activated nodes, because renewal
no longer needs it. Nothing is removed until the new road is
proven live, per the advance only rule.

## Limits stated plainly

The issuer is code in this repo, not a deployed service yet.
Deploying it, setting its secrets, pointing
activate.novamail.store at it, and baking the issuer public key
are the switch steps, and they need the owner word because they
touch live accounts. The invite and approval surfaces on the
phone are runtime methods today, mintInvite, approveNode and
pendingNodes on the activation client. A screen that shows the
invite as a code and lists pending nodes for one tap approval
is the next visible step, and until it lands the invite JSON
and approval move through those methods. Deployment hostnames
still ride the shared tunnel and the domain reconciler. Moving
deployment routes onto each node own tunnel needs a signed
routes sync with the issuer, which is designed for but not
built here. Firebase database rules must scope each node to
its own presence subtree by uid, as provisioning/README.md
states, and the live rules were not read or changed in this
work. A reinstall mints a new key and a new device id, so it
is a new node and joins again by invite or approval. That is
the honest shape of key based identity.
