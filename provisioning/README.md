# AGT fleet provisioning, automatic

Fleet provisioning is automatic. Nobody enters a secret on
any phone. The owner step is scan and approve only, and the
Phoenix provisioner does the rest. This folder holds
documentation only. The phone side protocol and its tests
live in the app, in the Kotlin activation package, mainly
FleetProvisioning and NodeActivationClient.

Status the app shows in Join fleet and Settings:

Mother gate ready.
Cloudflare Tunnel and DNS linked.
Firebase linked.
NovaBase live.
Scan and approve a fleet phone to add it.

Cloudflare carries Tunnel and DNS only for AGT fleet work.
No Cloudflare Worker, no KV, no Workers Routes and no
activate subdomain take any part in fleet provisioning,
pairing, issuing, registry or node traffic. That ban is the
owner law for this road, and nothing here may be rebuilt on
a Worker. Firebase carries presence, wake and the per node
key. NovaBase is the desk and backend inside the app. The
Supabase jobs table is only the intake queue between the
fleet phone and the Phoenix provisioner.

## The owner flow, scan and approve only

1. On the joining phone, open Join fleet and show its code.
2. On the mother phone, scan that code, compare the
   fingerprint, and confirm family trust.
3. The mother phone shows back a one time enrollment code
   bound to that joining phone. It lives ten minutes and
   works once.
4. On the joining phone, scan that code, compare the mother
   fingerprint with the mother phone screen, and confirm.

That is the whole owner step. Provisioning then runs
automatically. The joining phone gets its own Cloudflare
tunnel, its own DNS record and address under
novamail.store, and its own Firebase key. NovaBase stays
live inside the app. The mother phone keeps its own tunnel
and address and never shares them. No code carries a tunnel
token, a Firebase key or the mother address.

Other people owning a fleet under their own accounts comes
later, with a one time OAuth sign in. That road is a note
only today. It will never ask anyone to paste secrets.

## The road a joining phone takes

1. The phone generates a P256 credential key once and keeps
   the private half on the phone. Only the public half
   leaves, inside the signed request.
2. The phone ensures two hosts rows by device id in the
   Supabase intake: its own device row and the provisioner
   row, device id agt-fleet-provisioner. It then inserts one
   jobs row addressed to the provisioner host, kind
   fleet_provision_request, with the signed payload below
   and the fleet signature in the signature column.
3. The phone persists the pending job id and the request
   nonce in settings the moment the job lands. A restart, a
   network gap or a long queue resumes polling that same
   job. It never files a duplicate request while the
   pointer stands.
4. The phone polls the job status and result every two
   seconds, about a hundred seconds per round. Queued or
   claimed reads on screen as automatic provisioning
   running. Failed clears the pointer and says why in plain
   words. A dead enrollment code clears the stored invite
   too, so the phone waits for a fresh scan instead of
   looping.
5. Phoenix claims the job, checks the fleet signature, the
   enrollment invite, the mother fingerprint and the nonce,
   then does the management work on the Phoenix side:
   creates that phone own tunnel and its own subdomain DNS
   record through Cloudflare Tunnel and DNS only, and mints
   that phone own short lived Firebase key. Phoenix side
   credentials stay on the Phoenix side. They never ship in
   the APK, are never entered on a phone, and are never sent
   to a fleet phone.
6. The answer returns in the job result, Phoenix signed and
   sealed to the joining phone credential key. The phone
   verifies the Phoenix signature against the baked Phoenix
   trust key, opens the seal, and checks device, fingerprint,
   nonce, hostname, family and Firebase expiry before a
   single value is stored. A wrong key, a tampered seal or a
   bad signature is refused and nothing is stored.
7. From that moment the fleet phone stands on its own. It
   runs its own cloudflared with its own tunnel token,
   answers on its own subdomain, and renews its Firebase
   key with the same signed request before the key dies.
   Renewal asks for the tunnel token only when the phone
   holds none, so the long lived tunnel credential crosses
   the wire rarely, and always sealed.

## Wire contract

Request payload fields: v is 2, kind is activate or renew,
deviceId, fingerprint, publicKey, credentialPublicKey,
nonce, issuedAt, needTunnelToken, motherFingerprint, and
invite as an object or null. The invite object is exactly
FleetEnrollment.inviteJson parsed back to JSON, one fixed
key order. The fleet Ed25519 signature over these canonical
lines rides in the jobs signature column:

AGT_FLEET_PROVISION_1, kind, deviceId, fingerprint,
publicKey, credentialPublicKey, nonce, issuedAt, need as 1
or 0, motherFingerprint, inviteHash or a dash. Lines join
with a newline. inviteHash is the sha256 hex of
FleetEnrollment.inviteJson. motherFingerprint is the pinned
mother fingerprint, or a dash when none is pinned yet, as
on a renewal from a phone enrolled before the pin existed.

Result fields in the job result: status active, familyId,
deviceId, fingerprint, hostname, firebaseExpiresAt, nonce,
issuedAt, sealed with ephemeralPublicKey, iv and
ciphertext, and signature. The Phoenix Ed25519 signature
covers these canonical lines:

AGT_FLEET_PROVISION_ANSWER_1, status, familyId, deviceId,
fingerprint, hostname, nonce, issuedAt, firebaseExpiresAt,
and the sha256 hex of ephemeralPublicKey, iv and ciphertext
joined with dots. Lines join with a newline.

The seal is ECDH on P256 between an ephemeral key and the
phone credential public key, HKDF with SHA256, salt the
sha256 of AGT_FLEET_CREDENTIALS_1, fingerprint and nonce on
separate lines, info AGT_FLEET_CREDENTIALS_1, then AES 256
GCM with additional data fingerprint, deviceId and nonce
joined by vertical bars. The plaintext JSON carries
firebaseToken, tunnelToken, tunnelId, hostname, familyId,
deviceId, fingerprint, nonce and firebaseExpiresAt. Every
plaintext field must match the signed result around it, the
hostname must be this node own address, and the Firebase
expiry must still be in the future. The shared jobs table
therefore never holds a readable fleet secret.

## Revocation and DNS

Revocation ends renewal at once, which ends Firebase access
inside the hour, and removes that node own tunnel on the
provisioner side. Its DNS record is never deleted by AGT.
The record stands, and the hostname claim stands marked
revoked so no other node can take that address. A DNS
record comes out only when the owner personally names the
exact deletion, outside this system. Joining likewise
creates only the joining node own record and never
overwrites a record pointing elsewhere.

## When something is offline

The mother phone is needed only for the scan and approve
step. After enrollment is stored, provisioning and renewal
do not wait on the mother phone. If the fleet service or
the provisioner cannot be reached, the joining phone keeps
its pending job pointer, says automatic provisioning is
retrying in plain words, and resumes the same job. Existing
fleet phones keep working meanwhile: each holds its own
tunnel, subdomain and identity, so dashboards, deployments
and local work continue without the mother and without the
provisioner. Only a new join and a Firebase renewal wait.

## Firebase rules the mint assumes

Custom tokens carry uid equal to the device id and claims
agt, family and node fingerprint. Realtime Database rules
should scope each node to its own subtree, in this shape:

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

Wake, alert and feature pointer writes by Phoenix need
their own rule path or an admin road. Read the live rules
before changing them. This repo does not change live rules.

## Setup shape

There is nothing to set up and no secret to enter. Install
the Universal app, open Join fleet on both phones, scan,
approve, scan back, confirm. Mother gate ready, Cloudflare
Tunnel and DNS linked, Firebase linked, NovaBase live.
Token values are never logged on either side.

Design record: docs/NODE-ACTIVATION.md in the repo root.
