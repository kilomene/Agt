// AGT node activation core.
//
// This is the issuer logic that ends the fresh phone wait. A node
// proves who it is with the Ed25519 key it generated on device,
// proves family membership with a signed invite from an active
// family node (or a family approval of its pending registration,
// or the one time bootstrap code for the very first node), and
// the issuer answers with everything the node needs to stand on
// its own: a short lived Firebase custom token for its own uid,
// its own Cloudflare tunnel, and its own family dashboard
// hostname. Renewal is the same signed request, so the Firebase
// key refreshes itself for the life of the node and no keeper
// process on any other machine is in the road.
//
// The core is pure of transport. Storage, cryptography, tunnel
// provisioning and Firebase minting arrive as injected adapters,
// so the whole decision surface runs in socket free tests. The
// worker adapter beside this file wires the real services.
//
// Security shape, in one place:
// The Firebase service account and the Cloudflare API token live
// only in the issuer. Nothing secret is baked into the app, so
// extracting the APK yields no credential that can mint keys or
// create tunnels. The app carries only the issuer public key.
// Every request is signed by the node key, carries a fresh nonce
// and a timestamp inside a five minute window, and nonces are
// remembered so a captured request cannot be replayed. Every
// answer is signed by the issuer and echoes the request nonce,
// and the secret values inside are bound into that signature by
// their hashes, so a swapped token fails verification on device.
// An unknown node with no invite gets a pending registration and
// nothing else. It receives no Firebase key and no tunnel until
// a family node approves it or it presents a valid invite.
//
// The mother phone stands separate. Only its fingerprint is
// pinned in issuer config as the family trust root. The
// mother public key itself is presented inside each signed
// enrollment invite and each signed mother request, and it
// is accepted only when its hash equals the pinned
// fingerprint, so nobody copies a key value by hand and a
// fake mother key can never pass. A pinned mother can sign enrollment invites and
// approvals without ever registering as a node here, so it
// receives no issuer hostname, no issuer tunnel and no
// Firebase key from this service, and its own tunnel and
// address stay untouched. Every fleet phone still activates
// under its own identity and hostname. An invite from any
// other unregistered signer is the wrong mother and is
// refused. A revoked mother marker in the registry ends
// mother signed invites and approvals at once.

export const REQUEST_SCHEME = "AGT_NODE_ACTIVATION_1";
export const INVITE_SCHEME = "AGT_FAMILY_INVITE_1";
export const RESPONSE_SCHEME = "AGT_NODE_ACTIVATION_ANSWER_1";
export const APPROVE_SCHEME = "AGT_FAMILY_APPROVE_1";
export const REVOKE_SCHEME = "AGT_FAMILY_REVOKE_1";
export const PENDING_SCHEME = "AGT_FAMILY_PENDING_1";

export const DASHBOARD_PORT = 18790;
export const INTAKE_PORT = 18791;
export const HOSTNAME_SUFFIX = ".novamail.store";
export const MAX_CLOCK_SKEW_SEC = 300;
export const MAX_INVITE_LIFE_SEC = 3600;
export const NONCE_TTL_SEC = 900;
export const PENDING_CAP = 32;
export const FIREBASE_TOKEN_LIFE_SEC = 3600;

const HEX64 = /^[0-9a-f]{64}$/;
const NODE_ID = /^agt-[A-Za-z0-9]{4,32}$/;
const B64 = /^[A-Za-z0-9+/=_-]+$/;
const FAMILY_ID = /^[A-Za-z0-9_]{8,64}$/;

/** The short label a fingerprint earns. Twelve hex characters
 * of a SHA-256 fingerprint make accidental collision negligible,
 * and the registry still checks ownership before assigning. */
export function labelForFingerprint(fingerprint, length = 12) {
  return "agt-" + fingerprint.slice(0, length);
}

export function hostnameForLabel(label) {
  return label + HOSTNAME_SUFFIX;
}

export function isNodeHostname(hostname) {
  return /^agt-[0-9a-f]{12,60}\.novamail\.store$/.test(hostname || "");
}

/** Ingress for one node tunnel. The dashboard owns the hostname.
 * The intake door answers only its own signed paths on the same
 * hostname, so one address per node carries both doors and the
 * intake signature gate stays the lock it already is. Everything
 * else is a plain 404 from the edge. */
export function ingressPlan(hostname) {
  return [
    {
      hostname,
      path: "^/(jobs|specs|telemetry)(/.*)?$",
      service: `http://localhost:${INTAKE_PORT}`,
    },
    { hostname, service: `http://localhost:${DASHBOARD_PORT}` },
    { service: "http_status:404" },
  ];
}

/** Claims for the Firebase custom token. The uid is the device
 * id the app already uses for its presence node, and the claims
 * name the family and the fingerprint so database rules can
 * scope a node to its own subtree. */
export function firebaseClaims(node) {
  return {
    uid: node.deviceId,
    claims: { agt: true, family: node.familyId, node: node.fingerprint },
  };
}

function lines(parts) {
  return parts.join("\n");
}

/** The exact bytes a node signs for an activation or renewal
 * request. Fixed field lines, never JSON, so the phone and the
 * issuer cannot drift apart on escaping or key order. The invite
 * is bound by hash so swapping an invite after signing fails. */
export function canonicalRequest(req, inviteHash) {
  return lines([
    REQUEST_SCHEME,
    req.kind,
    req.deviceId,
    req.fingerprint,
    req.publicKey,
    req.nonce,
    String(req.issuedAt),
    req.needTunnelToken ? "1" : "0",
    inviteHash || "-",
  ]);
}

export function canonicalInvite(invite) {
  return lines([
    INVITE_SCHEME,
    invite.familyId,
    invite.inviterFingerprint,
    invite.inviteeFingerprint || "-",
    String(invite.expiresAt),
    invite.nonce,
  ]);
}

export function canonicalApprove(req) {
  return lines([
    APPROVE_SCHEME,
    req.familyId,
    req.approverFingerprint,
    req.subjectFingerprint,
    req.nonce,
    String(req.issuedAt),
  ]);
}

export function canonicalRevoke(req) {
  return lines([
    REVOKE_SCHEME,
    req.familyId,
    req.adminFingerprint,
    req.subjectFingerprint,
    req.nonce,
    String(req.issuedAt),
  ]);
}

export function canonicalPending(req) {
  return lines([
    PENDING_SCHEME,
    req.familyId,
    req.requesterFingerprint,
    req.nonce,
    String(req.issuedAt),
  ]);
}

/** The exact bytes the issuer signs over an answer. Secret values
 * ride as hashes. The node verifies this signature with the
 * issuer public key baked into the app before it stores a single
 * value from the answer. */
export function canonicalAnswer(answer, firebaseHash, tunnelHash) {
  return lines([
    RESPONSE_SCHEME,
    answer.status,
    answer.familyId || "-",
    answer.deviceId,
    answer.fingerprint,
    answer.hostname || "-",
    answer.nonce,
    String(answer.issuedAt),
    String(answer.firebaseExpiresAt || 0),
    firebaseHash || "-",
    tunnelHash || "-",
  ]);
}

function fail(status, error) {
  return { status, body: { error } };
}

function shapeOk(req) {
  return (
    req &&
    req.v === 1 &&
    (req.kind === "activate" || req.kind === "renew") &&
    NODE_ID.test(req.deviceId || "") &&
    HEX64.test(req.fingerprint || "") &&
    typeof req.publicKey === "string" &&
    req.publicKey.length >= 40 &&
    req.publicKey.length <= 64 &&
    B64.test(req.publicKey) &&
    typeof req.nonce === "string" &&
    req.nonce.length >= 16 &&
    req.nonce.length <= 64 &&
    B64.test(req.nonce) &&
    Number.isInteger(req.issuedAt)
  );
}

function freshEnough(issuedAt, nowSec) {
  return Math.abs(nowSec - issuedAt) <= MAX_CLOCK_SKEW_SEC;
}

async function rateLimited(deps, key, cap, nowSec) {
  const bucket = Math.floor(nowSec / 3600);
  const storeKey = `rl:${key}:${bucket}`;
  const current = (await deps.store.get(storeKey)) || { count: 0 };
  if (current.count >= cap) return true;
  await deps.store.put(storeKey, { count: current.count + 1 }, 3700);
  return false;
}

async function nonceSeen(deps, fingerprint, nonce) {
  const key = `nonce:${fingerprint}:${nonce}`;
  if (await deps.store.get(key)) return true;
  await deps.store.put(key, { at: 1 }, NONCE_TTL_SEC);
  return false;
}

async function allocateHostname(deps, fingerprint) {
  for (const length of [12, 16, 20, 24, 32, 48, 64]) {
    const hostname = hostnameForLabel(labelForFingerprint(fingerprint, length));
    const owner = await deps.store.get(`host:${hostname}`);
    if (!owner || owner.fingerprint === fingerprint) {
      await deps.store.put(`host:${hostname}`, { fingerprint });
      return hostname;
    }
  }
  return null;
}

async function signAnswer(deps, answer) {
  const firebaseHash = answer.firebaseToken
    ? await deps.crypto.sha256hex(answer.firebaseToken)
    : "-";
  const tunnelHash = answer.tunnelToken
    ? await deps.crypto.sha256hex(answer.tunnelToken)
    : "-";
  const signature = await deps.crypto.signIssuer(
    canonicalAnswer(answer, firebaseHash, tunnelHash)
  );
  return { ...answer, signature };
}

/** Provision or refresh everything an active node needs and
 * answer with the signed bundle. Idempotent: a node that already
 * owns a tunnel keeps it, and the tunnel token is only sent when
 * the node asks for it, so routine Firebase renewal does not
 * spray the long lived tunnel credential across the wire. */
async function activeAnswer(deps, node, req, nowSec) {
  if (!node.hostname) {
    node.hostname = await allocateHostname(deps, node.fingerprint);
    if (!node.hostname) return fail(500, "hostname allocation failed");
  }
  const tunnel = await deps.provision.ensureTunnel(node);
  node.tunnelId = tunnel.tunnelId;
  await deps.provision.setIngress(node.tunnelId, ingressPlan(node.hostname));
  await deps.provision.ensureDns(node.hostname, node.tunnelId);
  node.lastSeenAt = nowSec;
  await deps.store.put(`node:${node.fingerprint}`, node);
  const { uid, claims } = firebaseClaims(node);
  const minted = await deps.mintFirebase(uid, claims, nowSec);
  const answer = {
    v: 1,
    status: "active",
    familyId: node.familyId,
    deviceId: node.deviceId,
    fingerprint: node.fingerprint,
    hostname: node.hostname,
    dashboardUrl: `https://${node.hostname}`,
    firebaseToken: minted.token,
    firebaseExpiresAt: minted.expiresAt,
    nonce: req.nonce,
    issuedAt: nowSec,
  };
  if (req.needTunnelToken || tunnel.freshToken) {
    answer.tunnelToken = tunnel.token;
    answer.tunnelId = node.tunnelId;
  }
  return { status: 200, body: await signAnswer(deps, answer) };
}

/** The pinned mother trust root from issuer config, or null
 * when this deployment has not pinned one. Fingerprint only:
 * the mother public key arrives presented inside the signed
 * invite or signed mother request and is trusted only when
 * its hash equals this pin. The mother private key never
 * leaves the mother phone. */
function pinnedMother(deps) {
  const config = deps.config || {};
  if (!HEX64.test(config.motherFingerprint || "")) {
    return null;
  }
  return { fingerprint: config.motherFingerprint };
}

function presentedKeyShape(key) {
  return (
    typeof key === "string" &&
    key.length >= 40 &&
    key.length <= 64 &&
    B64.test(key)
  );
}

/** A presented mother public key earns trust one way only:
 * its fingerprint hash equals the pinned mother fingerprint.
 * Anything else, missing, malformed or a different key that
 * merely claims the mother name, returns null. */
async function trustedMotherKey(deps, presentedKey) {
  const mother = pinnedMother(deps);
  if (!mother || !presentedKeyShape(presentedKey)) return null;
  const hash = await deps.crypto.fingerprintOf(presentedKey);
  return hash === mother.fingerprint ? presentedKey : null;
}

async function isRevoked(deps, fingerprint) {
  return Boolean(await deps.store.get(`revoked:${fingerprint}`));
}

/** Claim the one family this issuer serves, or confirm the
 * claim already standing. The first valid mother invite or
 * mother approval names the family. Every later invite and
 * approval must name that same family. Returns false on a
 * family mismatch. */
async function claimFamily(deps, familyId, nowSec) {
  const standing = await deps.store.get("family:main");
  if (standing) return standing.familyId === familyId;
  await deps.store.put("family:main", { familyId, createdAt: nowSec });
  return true;
}

async function checkInvite(deps, req, nowSec) {
  const invite = req.invite;
  if (!invite || typeof invite !== "object") return "no invite";
  if (!FAMILY_ID.test(invite.familyId || "")) return "bad invite";
  if (!HEX64.test(invite.inviterFingerprint || "")) return "bad invite";
  if (invite.inviteeFingerprint && !HEX64.test(invite.inviteeFingerprint)) {
    return "bad invite";
  }
  if (
    typeof invite.nonce !== "string" ||
    invite.nonce.length < 16 ||
    invite.nonce.length > 64 ||
    !B64.test(invite.nonce) ||
    typeof invite.signature !== "string" ||
    invite.signature.length < 80
  ) {
    return "bad invite";
  }
  if (!Number.isInteger(invite.expiresAt)) return "bad invite";
  if (invite.expiresAt <= nowSec) return "invite expired";
  if (invite.expiresAt - nowSec > MAX_INVITE_LIFE_SEC) return "bad invite";
  if (
    invite.inviteeFingerprint &&
    invite.inviteeFingerprint !== req.fingerprint
  ) {
    return "invite names another node";
  }
  if (invite.inviterFingerprint === req.fingerprint) {
    return "invite names itself";
  }
  if (await isRevoked(deps, req.fingerprint)) return "node revoked";
  if (await isRevoked(deps, invite.inviterFingerprint)) {
    return "inviter revoked";
  }
  const mother = pinnedMother(deps);
  const fromMother =
    mother && invite.inviterFingerprint === mother.fingerprint;
  const inviter = await deps.store.get(`node:${invite.inviterFingerprint}`);
  let inviterPublicKey = null;
  if (inviter && inviter.status === "revoked") return "inviter revoked";
  if (inviter && inviter.status === "active") {
    if (inviter.familyId !== invite.familyId) {
      return "invite family mismatch";
    }
    inviterPublicKey = inviter.publicKey;
  } else if (fromMother) {
    const standing = await deps.store.get("family:main");
    if (standing && standing.familyId !== invite.familyId) {
      return "invite family mismatch";
    }
    inviterPublicKey = await trustedMotherKey(
      deps, invite.inviterPublicKey
    );
    if (!inviterPublicKey) return "mother key does not match pin";
  } else if (mother) {
    return "wrong mother";
  } else {
    return "inviter not active";
  }
  const ok = await deps.crypto.verify(
    inviterPublicKey,
    canonicalInvite(invite),
    invite.signature || ""
  );
  if (!ok) return "invite signature refused";
  const usedKey =
    `invite-used:${invite.inviterFingerprint}:${invite.nonce}`;
  if (await deps.store.get(usedKey)) return "invite already used";
  if (fromMother && !(await claimFamily(deps, invite.familyId, nowSec))) {
    return "invite family mismatch";
  }
  await deps.store.put(usedKey, { by: req.fingerprint }, MAX_INVITE_LIFE_SEC + 600);
  return null;
}

/** Activation and renewal share one road. Renewal is simply an
 * already active node asking again, which is what makes the
 * Firebase key self refreshing with nobody in the loop. */
export async function handleActivate(deps, req, meta = {}) {
  const nowSec = deps.nowSec();
  if (!shapeOk(req)) return fail(400, "bad request shape");
  if (!freshEnough(req.issuedAt, nowSec)) return fail(400, "stale request");
  if (meta.ip && (await rateLimited(deps, `ip:${meta.ip}`, 120, nowSec))) {
    return fail(429, "too many requests");
  }
  if (await rateLimited(deps, `fp:${req.fingerprint}`, 240, nowSec)) {
    return fail(429, "too many requests");
  }
  const inviteHash = req.invite
    ? await deps.crypto.sha256hex(JSON.stringify(req.invite))
    : "-";
  const signatureOk = await deps.crypto.verify(
    req.publicKey,
    canonicalRequest(req, inviteHash),
    req.signature || ""
  );
  if (!signatureOk) return fail(401, "signature refused");
  const fingerprintOk = await deps.crypto.fingerprintOf(req.publicKey);
  if (fingerprintOk !== req.fingerprint) {
    return fail(401, "fingerprint does not match key");
  }
  if (await nonceSeen(deps, req.fingerprint, req.nonce)) {
    return fail(409, "nonce already used");
  }

  const bound = await deps.store.get(`device:${req.deviceId}`);
  if (bound && bound.fingerprint !== req.fingerprint) {
    return fail(409, "device id belongs to another node");
  }

  const existing = await deps.store.get(`node:${req.fingerprint}`);
  if (existing && existing.status === "revoked") {
    return fail(403, "node revoked");
  }
  if (await isRevoked(deps, req.fingerprint)) {
    return fail(403, "node revoked");
  }
  const mother = pinnedMother(deps);
  if (mother && req.fingerprint === mother.fingerprint) {
    // The mother stands separate. This service never seats it
    // on an issuer hostname or tunnel and never mints its
    // Firebase key. It only signs invites and approvals.
    return fail(403, "mother phone stands separate");
  }
  if (existing && existing.status === "active") {
    if (existing.publicKey !== req.publicKey) {
      return fail(401, "key does not match registration");
    }
    existing.deviceId = req.deviceId;
    await deps.store.put(`device:${req.deviceId}`, {
      fingerprint: req.fingerprint,
    });
    return activeAnswer(deps, existing, req, nowSec);
  }
  if (req.kind === "renew") return fail(403, "node not active");

  // Bootstrap: the very first node, one time only. The operator
  // sets the bootstrap code hash as an issuer secret at deploy
  // time and enters the code once on the first phone. After that
  // the code is burned and every later node joins by invite or
  // approval. No standing shared secret survives bootstrap.
  if (req.bootstrap && deps.config && deps.config.bootstrapHash) {
    const family = await deps.store.get("family:main");
    const burned = await deps.store.get("bootstrap:burned");
    const presented = await deps.crypto.sha256hex(String(req.bootstrap));
    if (!family && !burned && presented === deps.config.bootstrapHash) {
      const familyId = "fam_" + req.fingerprint.slice(0, 16);
      const node = {
        fingerprint: req.fingerprint,
        publicKey: req.publicKey,
        deviceId: req.deviceId,
        familyId,
        role: "admin",
        status: "active",
        hostname: null,
        tunnelId: null,
        createdAt: nowSec,
        lastSeenAt: nowSec,
      };
      await deps.store.put("family:main", { familyId, createdAt: nowSec });
      await deps.store.put("bootstrap:burned", { at: nowSec });
      await deps.store.put(`node:${node.fingerprint}`, node);
      await deps.store.put(`device:${req.deviceId}`, {
        fingerprint: req.fingerprint,
      });
      await deps.store.delete(`pending:${req.fingerprint}`);
      return activeAnswer(deps, node, req, nowSec);
    }
    return fail(403, "bootstrap refused");
  }

  if (req.invite) {
    const refusal = await checkInvite(deps, req, nowSec);
    if (refusal) return fail(403, refusal);
    const node = {
      fingerprint: req.fingerprint,
      publicKey: req.publicKey,
      deviceId: req.deviceId,
      familyId: req.invite.familyId,
      role: "member",
      status: "active",
      hostname: null,
      tunnelId: null,
      createdAt: nowSec,
      lastSeenAt: nowSec,
    };
    await deps.store.put(`node:${node.fingerprint}`, node);
    await deps.store.put(`device:${req.deviceId}`, {
      fingerprint: req.fingerprint,
    });
    await deps.store.delete(`pending:${req.fingerprint}`);
    return activeAnswer(deps, node, req, nowSec);
  }

  // No invite and no bootstrap: register as pending and answer
  // with a signed pending state. The node polls on its backoff
  // and activates itself the moment a family node approves it.
  // Nothing secret is issued on this road.
  const pending = await deps.store.list("pending:");
  const already = pending.some(
    (entry) => entry.key === `pending:${req.fingerprint}`
  );
  if (!already && pending.length >= PENDING_CAP) {
    return fail(429, "pending list full");
  }
  await deps.store.put(`pending:${req.fingerprint}`, {
    fingerprint: req.fingerprint,
    publicKey: req.publicKey,
    deviceId: req.deviceId,
    firstSeenAt: existing ? existing.firstSeenAt || nowSec : nowSec,
    lastSeenAt: nowSec,
  });
  const family = await deps.store.get("family:main");
  const answer = {
    v: 1,
    status: "pending",
    familyId: family ? family.familyId : null,
    deviceId: req.deviceId,
    fingerprint: req.fingerprint,
    hostname: null,
    firebaseExpiresAt: 0,
    nonce: req.nonce,
    issuedAt: nowSec,
  };
  return { status: 200, body: await signAnswer(deps, answer) };
}

async function signedFamilyNode(deps, fingerprint, publicKeyHint) {
  const node = await deps.store.get(`node:${fingerprint}`);
  if (!node || node.status !== "active") return null;
  if (publicKeyHint && node.publicKey !== publicKeyHint) return null;
  return node;
}

/** Who may approve, list pending and revoke: an active family
 * node in the named family, or the pinned mother for the
 * claimed family, or for the family its first approval is
 * about to claim. A revoked signer holds no authority. The
 * mother result is synthetic and is never stored as a node. */
async function signedFamilyAuthority(
  deps, fingerprint, familyId, presentedKey
) {
  if (await isRevoked(deps, fingerprint)) return null;
  const node = await signedFamilyNode(deps, fingerprint);
  if (node) {
    return node.familyId === familyId ? node : null;
  }
  const mother = pinnedMother(deps);
  if (!mother || fingerprint !== mother.fingerprint) return null;
  const motherKey = await trustedMotherKey(deps, presentedKey);
  if (!motherKey) return null;
  const standing = await deps.store.get("family:main");
  if (standing && standing.familyId !== familyId) return null;
  return {
    fingerprint: mother.fingerprint,
    publicKey: motherKey,
    familyId,
    role: "admin",
    status: "active",
    mother: true,
  };
}

/** A family node approves a pending registration. The approval
 * is signed by the approving node key, so the issuer never has
 * to trust a session or a password for this decision. */
export async function handleApprove(deps, req) {
  const nowSec = deps.nowSec();
  if (
    !req ||
    req.v !== 1 ||
    !FAMILY_ID.test(req.familyId || "") ||
    !HEX64.test(req.approverFingerprint || "") ||
    !HEX64.test(req.subjectFingerprint || "") ||
    !Number.isInteger(req.issuedAt)
  ) {
    return fail(400, "bad request shape");
  }
  if (!freshEnough(req.issuedAt, nowSec)) return fail(400, "stale request");
  const approver = await signedFamilyAuthority(
    deps, req.approverFingerprint, req.familyId, req.approverPublicKey
  );
  if (!approver) {
    return fail(403, "approver not in family");
  }
  const mother = pinnedMother(deps);
  if (mother && req.subjectFingerprint === mother.fingerprint) {
    return fail(403, "mother phone stands separate");
  }
  if (await isRevoked(deps, req.subjectFingerprint)) {
    return fail(403, "node revoked");
  }
  const ok = await deps.crypto.verify(
    approver.publicKey,
    canonicalApprove(req),
    req.signature || ""
  );
  if (!ok) return fail(401, "signature refused");
  if (await nonceSeen(deps, req.approverFingerprint, req.nonce)) {
    return fail(409, "nonce already used");
  }
  const pending = await deps.store.get(`pending:${req.subjectFingerprint}`);
  if (!pending) return fail(404, "no such pending node");
  if (!(await claimFamily(deps, req.familyId, nowSec))) {
    return fail(403, "approver not in family");
  }
  const node = {
    fingerprint: pending.fingerprint,
    publicKey: pending.publicKey,
    deviceId: pending.deviceId,
    familyId: req.familyId,
    role: "member",
    status: "active",
    hostname: null,
    tunnelId: null,
    createdAt: nowSec,
    lastSeenAt: nowSec,
  };
  await deps.store.put(`node:${node.fingerprint}`, node);
  await deps.store.put(`device:${node.deviceId}`, {
    fingerprint: node.fingerprint,
  });
  await deps.store.delete(`pending:${node.fingerprint}`);
  return { status: 200, body: { approved: node.fingerprint } };
}

/** List pending registrations for a family node, signed request
 * only. Public keys and device ids are not secret; the list
 * still stays behind a family signature so strangers cannot
 * enumerate who is waiting. */
export async function handlePending(deps, req) {
  const nowSec = deps.nowSec();
  if (
    !req ||
    req.v !== 1 ||
    !FAMILY_ID.test(req.familyId || "") ||
    !HEX64.test(req.requesterFingerprint || "") ||
    !Number.isInteger(req.issuedAt)
  ) {
    return fail(400, "bad request shape");
  }
  if (!freshEnough(req.issuedAt, nowSec)) return fail(400, "stale request");
  const requester = await signedFamilyAuthority(
    deps, req.requesterFingerprint, req.familyId, req.requesterPublicKey
  );
  if (!requester) {
    return fail(403, "requester not in family");
  }
  const ok = await deps.crypto.verify(
    requester.publicKey,
    canonicalPending(req),
    req.signature || ""
  );
  if (!ok) return fail(401, "signature refused");
  if (await nonceSeen(deps, req.requesterFingerprint, req.nonce)) {
    return fail(409, "nonce already used");
  }
  const pending = await deps.store.list("pending:");
  return {
    status: 200,
    body: {
      pending: pending.map((entry) => ({
        fingerprint: entry.value.fingerprint,
        deviceId: entry.value.deviceId,
        firstSeenAt: entry.value.firstSeenAt,
        lastSeenAt: entry.value.lastSeenAt,
      })),
    },
  };
}

/** Revoke a node. Admin only, mother included as admin while
 * standing separate. Renewal stops at once, which ends
 * Firebase access inside the hour, and the node tunnel is
 * removed through the provisioning adapter. The DNS record
 * is never deleted here. It stands until the owner
 * personally names the exact deletion. The hostname claim
 * also stands, marked revoked, so no other node can be
 * seated on that address. */
export async function handleRevoke(deps, req) {
  const nowSec = deps.nowSec();
  if (
    !req ||
    req.v !== 1 ||
    !FAMILY_ID.test(req.familyId || "") ||
    !HEX64.test(req.adminFingerprint || "") ||
    !HEX64.test(req.subjectFingerprint || "") ||
    !Number.isInteger(req.issuedAt)
  ) {
    return fail(400, "bad request shape");
  }
  if (!freshEnough(req.issuedAt, nowSec)) return fail(400, "stale request");
  const admin = await signedFamilyAuthority(
    deps, req.adminFingerprint, req.familyId, req.adminPublicKey
  );
  if (!admin || admin.role !== "admin") {
    return fail(403, "admin only");
  }
  const mother = pinnedMother(deps);
  if (mother && req.subjectFingerprint === mother.fingerprint) {
    return fail(400, "mother cannot be revoked here");
  }
  if (req.subjectFingerprint === req.adminFingerprint) {
    return fail(400, "admin cannot revoke itself");
  }
  const ok = await deps.crypto.verify(
    admin.publicKey,
    canonicalRevoke(req),
    req.signature || ""
  );
  if (!ok) return fail(401, "signature refused");
  if (await nonceSeen(deps, req.adminFingerprint, req.nonce)) {
    return fail(409, "nonce already used");
  }
  const subject = await deps.store.get(`node:${req.subjectFingerprint}`);
  if (!subject) return fail(404, "no such node");
  subject.status = "revoked";
  subject.revokedAt = nowSec;
  await deps.store.put(`node:${subject.fingerprint}`, subject);
  await deps.store.put(`revoked:${subject.fingerprint}`, {
    at: nowSec,
    by: req.adminFingerprint,
  });
  if (subject.hostname) {
    await deps.store.put(`host:${subject.hostname}`, {
      fingerprint: subject.fingerprint,
      revoked: true,
    });
  }
  await deps.provision.removeNode(subject);
  return { status: 200, body: { revoked: subject.fingerprint } };
}
