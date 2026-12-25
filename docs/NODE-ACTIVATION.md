# Node activation, automatic provisioning

## Why a fresh phone waited

Three facts combined into the wait. The Firebase key was
minted by a keeper process on another machine, and the own
road keeper knew exactly one device id and one desk
address, so a fresh install with a new device id was
invisible to it. The Firebase leg itself only waited, it
never asked. And every install carried the same baked
tunnel token for the same hostname, so two nodes could
never both own the public address, and a fresh node had no
address of its own for anyone to reach.

An earlier road put a gate office inside the mother phone
and asked the owner to enter management credentials there.
That owner step is gone. Nobody enters a secret on any
phone now.

## Scan and approve, then automatic

The mother phone keeps its own tunnel and address and never
shares them. Mother gate ready. Cloudflare Tunnel and DNS
linked. Firebase linked. NovaBase live. Adding a fleet
phone is scan and approve only:

1. The joining phone shows its Join fleet code.
2. The mother phone scans it, compares the fingerprint and
   confirms family trust.
3. The mother phone shows back a one time enrollment code
   bound to that joining phone, alive ten minutes.
4. The joining phone scans it, compares the mother
   fingerprint and confirms.

Provisioning then runs automatically through the Phoenix
provisioner. The joining phone signs a provisioning request
with the Ed25519 identity it generated on device, presents
the enrollment invite as family proof, and leaves the
request as a job in the Supabase jobs intake addressed to
the provisioner host row, device id agt-fleet-provisioner,
kind fleet_provision_request. Phoenix checks the signature,
the invite, the mother fingerprint and the nonce, creates
that node own Cloudflare tunnel and its own subdomain DNS
record, and mints that node own Firebase key. Cloudflare
carries Tunnel and DNS only for AGT. No Cloudflare Worker,
no KV, no Workers Routes and no activate subdomain take any
part in fleet provisioning, pairing, issuing, registry or
node traffic. That is the owner law for AGT. Firebase
carries presence, wake and the per node key. NovaBase is
the desk and backend inside the app. Supabase is only the
intake queue.

Phoenix side credentials stay on the Phoenix side. They
never ship in the APK, are never entered on a phone, and
are never sent to a fleet phone. A fleet phone receives
only its own tunnel token, its own hostname and its own
short lived Firebase key, sealed to itself as below.
Extracting the APK yields no credential that can mint keys
or create tunnels.

Other people owning a fleet under their own accounts comes
later, with a one time OAuth sign in. That road is a note
only today. It will never ask anyone to paste secrets.

## Identity, credential key and address

The node identity is its Ed25519 public key. The
fingerprint, the SHA256 of the raw public key, names the
node, the same rule the mesh layer already speaks. The
device id stays as the job plane and presence name it
already is, and the provisioner binds it to exactly one
fingerprint, so a different key can never claim an existing
device id.

Beside the identity, the phone generates one P256
credential key and keeps the private half in settings on
the phone, PKCS8 base64, with the public half SPKI base64.
Only the public half leaves, inside the signed request.
The provisioner seals the answer secrets to that public
key, so the shared jobs table never holds a readable fleet
secret, and only this phone can open its own bundle.

The family dashboard hostname derives from the fingerprint.
The label is the letters agt plus the first twelve hex
characters of the fingerprint, joined as one label under
novamail.store. The provisioner checks the label is
unclaimed and lengthens it on the rare collision. The
phone refuses any answer whose hostname is not its own
address in that shape, so an answer can never seat it on
another node address or the mother address. Deployment
slugs in the node label shape are reserved in the app, and
the domain reconciler only deletes DNS records that point
at the shared legacy tunnel, so node records are outside
its reach. The dashboard owns the hostname, and the intake
door answers only its signed paths on the same hostname,
so one address per node carries both doors.

## Roads

Activate and renew share one signed request. The payload
carries v 2, kind, deviceId, fingerprint, publicKey,
credentialPublicKey, nonce, issuedAt, needTunnelToken,
motherFingerprint, and invite as an object or null. The
invite object is exactly FleetEnrollment.inviteJson parsed
back to JSON. The fleet signature over fixed canonical
lines rides in the jobs signature column:

AGT_FLEET_PROVISION_1, kind, deviceId, fingerprint,
publicKey, credentialPublicKey, nonce, issuedAt, need as 1
or 0, motherFingerprint, inviteHash or a dash, joined with
newlines. inviteHash is the sha256 hex of
FleetEnrollment.inviteJson. motherFingerprint is the pinned
mother fingerprint or a dash when none is pinned yet.

The phone ensures its own hosts row and the provisioner
hosts row by device id, inserts the job, and persists the
pending job id and request nonce in settings at once. It
polls status and result every two seconds, about a hundred
seconds per round. Queued or claimed reads as automatic
provisioning running. A restart resumes polling the same
job from the persisted pointer and never files a duplicate
request while the pointer stands. Failed clears the
pointer and says why in plain words, and a dead enrollment
code clears the stored invite so the phone waits for a
fresh scan instead of looping. A vanished job clears the
pointer and the next round files one fresh request.

An active node gets a fresh Firebase token every renewal
and its tunnel token only when it asks, so routine renewal
does not spray the long lived tunnel credential. A fresh
node with a valid enrollment code activates in one step.
There is no pending approval list on the mother phone any
more: the scan and approve enrollment is the approval, and
the provisioner burns the invite nonce after one use.
Revocation ends renewal at once, which ends Firebase
access inside the hour, and removes that node own tunnel
on the provisioner side. Its DNS record is never deleted
by AGT. It stands until the owner personally names the
exact deletion, and the hostname claim stands marked
revoked so no other node can take that address.

## The sealed answer

The job result carries status active, familyId, deviceId,
fingerprint, hostname, firebaseExpiresAt, nonce, issuedAt,
sealed ephemeralPublicKey, iv and ciphertext, and
signature. The Phoenix Ed25519 signature covers fixed
canonical lines:

AGT_FLEET_PROVISION_ANSWER_1, status, familyId, deviceId,
fingerprint, hostname, nonce, issuedAt, firebaseExpiresAt,
and the sha256 hex of ephemeralPublicKey, iv and ciphertext
joined with dots, lines joined with newlines. The phone
verifies it against the baked Phoenix trust key.

The seal is ECDH on P256 between an ephemeral key and the
phone credential public key, HKDF with SHA256, salt the
sha256 of AGT_FLEET_CREDENTIALS_1, fingerprint and nonce on
separate lines, info AGT_FLEET_CREDENTIALS_1, then AES 256
GCM with additional data fingerprint, deviceId and nonce
joined by vertical bars. The plaintext JSON carries
firebaseToken, tunnelToken, tunnelId, hostname, familyId,
deviceId, fingerprint, nonce and firebaseExpiresAt. The
phone checks every plaintext field against the signed
result around it, checks the hostname is its own address,
the family is the joined family, the nonce echoes its
request, and the Firebase key is present and still alive.
A wrong credential key, a tampered ciphertext or a bad
signature is refused, the pending pointer clears, and
nothing is stored.

## When something is offline

The mother phone is needed only for the scan and approve
step. After enrollment is stored, provisioning and renewal
do not wait on her. If the fleet service or the
provisioner cannot be reached, the phone keeps its pending
job pointer, says automatic provisioning is retrying in
plain words, and resumes the same job when the road
returns. Existing fleet phones keep working meanwhile:
each holds its own tunnel, subdomain and identity, so
dashboards, deployments and local work continue. Only a
new join and a Firebase renewal wait.

## What ships where

The phone side is the activation package:
FleetEnrollment for the scan and approve code,
FleetProvisioning for the canonical lines, credential key
and sealed answer, and NodeActivationClient for the jobs
intake transport, pending job resume and renewal loop. The
settings fields hold the node tunnel, hostname, family,
enrollment invite, mother pin, spent enrollment nonces,
the credential key pair, and the pending provisioning job
id and nonce. Join fleet and Settings show the automatic
status and the scan and approve road only. There is no
secret entry field, no pending approvals list, and no
fleet endpoint on the mother phone: the old fleet paths
answer plain and closed. The retired mother local gate
core stays compiling unused with its fake seam tests until
a later cleanup removes it whole. The provisioning folder
holds documentation only, provisioning/README.md, with the
wire contract and the Firebase rules the mint assumes.
Telemetry reports activation state, node hostname and
fingerprint with no secret values.

## Rollout, additive at every step

A phone with no enrollment stored stays dormant and names
the one owner step, scan an enrollment code. Every current
road carries an already active phone exactly as before,
and its next renewal simply rides the automatic road. The
mother phone does not activate and needs no enrollment
code. Fleet phones join by scan and approve enrollment
only. Nothing about the mother own tunnel, address or
deployments changes, and delivery of this road is the
Universal build. The keeper then retires for activated
nodes, because renewal runs through the provisioner.

## Limits stated plainly

Provisioning and renewal need the jobs intake reachable
and the Phoenix provisioner claiming its queue. That is
the honest price of keeping management credentials off
every phone and off any Worker, and existing fleet phones
ride through an outage on their own tunnels. The intake
row policies must let the baked anon key ensure hosts rows
by device id, insert a job for the provisioner host, and
read that job status and result back. The request and
answer signatures, the invite burn and the seal are what
make that open intake safe: an unsigned or replayed
request issues nothing, and a readable secret never sits
in the table. Deployment hostnames still ride the shared
tunnel and the domain reconciler. Moving deployment routes
onto each node own tunnel needs a signed routes sync,
designed for but not built here. Firebase database rules
must scope each node to its own presence subtree by uid,
as provisioning/README.md states, and the live rules were
not read or changed in this work. A reinstall mints a new
key and a new device id, so it is a new node and joins
again by scan and approve. That is the honest shape of key
based identity.
