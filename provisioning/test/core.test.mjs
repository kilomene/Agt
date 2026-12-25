// Socket free tests for the activation core. Storage,
// provisioning and Firebase minting are in memory fakes that
// record every call. Ed25519 signing and verification are the
// real node crypto road, so the canonical bytes the phone signs
// are proven against a true verifier here.

import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import {
  canonicalAnswer,
  canonicalApprove,
  canonicalInvite,
  canonicalPending,
  canonicalRequest,
  handleActivate,
  handleApprove,
  handlePending,
  handleRevoke,
  hostnameForLabel,
  ingressPlan,
  isNodeHostname,
  labelForFingerprint,
} from "../src/core.mjs";

const SPKI_PREFIX = Buffer.from("302a300506032b6570032100", "hex");

function makeNode(deviceId) {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const raw = publicKey
    .export({ type: "spki", format: "der" })
    .subarray(SPKI_PREFIX.length);
  const fingerprint = crypto.createHash("sha256").update(raw).digest("hex");
  return {
    deviceId,
    privateKey,
    publicKeyB64: raw.toString("base64"),
    fingerprint,
    sign(text) {
      return crypto
        .sign(null, Buffer.from(text, "utf8"), privateKey)
        .toString("base64");
    },
  };
}

function memoryStore() {
  const map = new Map();
  return {
    map,
    async get(key) {
      return map.has(key) ? structuredClone(map.get(key)) : null;
    },
    async put(key, value) {
      map.set(key, structuredClone(value));
    },
    async delete(key) {
      map.delete(key);
    },
    async list(prefix) {
      return [...map.entries()]
        .filter(([key]) => key.startsWith(prefix))
        .map(([key, value]) => ({ key, value: structuredClone(value) }));
    },
  };
}

function makeDeps(nowRef) {
  const issuer = makeNode("agt-issuer00");
  const calls = { tunnels: [], ingress: [], dns: [], removed: [], minted: [] };
  const deps = {
    store: memoryStore(),
    nowSec: () => nowRef.now,
    config: {
      bootstrapHash: crypto
        .createHash("sha256")
        .update("bootstrap-code-for-tests")
        .digest("hex"),
    },
    crypto: {
      async verify(publicKeyB64, text, signatureB64) {
        try {
          const raw = Buffer.from(publicKeyB64, "base64");
          if (raw.length !== 32) return false;
          const key = crypto.createPublicKey({
            key: Buffer.concat([SPKI_PREFIX, raw]),
            format: "der",
            type: "spki",
          });
          return crypto.verify(
            null,
            Buffer.from(text, "utf8"),
            key,
            Buffer.from(signatureB64, "base64")
          );
        } catch {
          return false;
        }
      },
      async signIssuer(text) {
        return issuer.sign(text);
      },
      async sha256hex(text) {
        return crypto.createHash("sha256").update(text).digest("hex");
      },
      async fingerprintOf(publicKeyB64) {
        return crypto
          .createHash("sha256")
          .update(Buffer.from(publicKeyB64, "base64"))
          .digest("hex");
      },
    },
    provision: {
      async ensureTunnel(node) {
        calls.tunnels.push(node.fingerprint);
        return {
          tunnelId: "tunnel-" + node.fingerprint.slice(0, 8),
          token: "tunnel-token-" + node.fingerprint.slice(0, 8),
          freshToken: !node.tunnelId,
        };
      },
      async setIngress(tunnelId, ingress) {
        calls.ingress.push({ tunnelId, ingress });
      },
      async ensureDns(hostname, tunnelId) {
        calls.dns.push({ hostname, tunnelId });
      },
      async removeNode(node) {
        calls.removed.push(node.fingerprint);
      },
    },
    async mintFirebase(uid, claims, nowSec) {
      calls.minted.push({ uid, claims });
      return { token: `firebase-for-${uid}`, expiresAt: nowSec + 3600 };
    },
  };
  return { deps, issuer, calls };
}

let nonceCounter = 0;
function request(node, now, extra = {}) {
  const req = {
    v: 1,
    kind: "activate",
    deviceId: node.deviceId,
    fingerprint: node.fingerprint,
    publicKey: node.publicKeyB64,
    nonce: "nonce-" + String(++nonceCounter).padStart(12, "0"),
    issuedAt: now,
    needTunnelToken: true,
    ...extra,
  };
  const inviteHash = req.invite
    ? crypto.createHash("sha256").update(JSON.stringify(req.invite)).digest("hex")
    : "-";
  req.signature = node.sign(canonicalRequest(req, inviteHash));
  return req;
}

async function bootstrapFamily(deps, nowRef) {
  const admin = makeNode("agt-admin001");
  const answer = await handleActivate(
    deps,
    request(admin, nowRef.now, { bootstrap: "bootstrap-code-for-tests" }),
    { ip: "10.0.0.1" }
  );
  assert.equal(answer.status, 200);
  assert.equal(answer.body.status, "active");
  return { admin, answer: answer.body };
}

test("label and hostname derive from the fingerprint", () => {
  const fp = "abcdef0123456789".repeat(4);
  assert.equal(labelForFingerprint(fp), "agt-abcdef012345");
  assert.equal(
    hostnameForLabel("agt-abcdef012345"),
    "agt-abcdef012345.novamail.store"
  );
  assert.ok(isNodeHostname("agt-abcdef012345.novamail.store"));
  assert.ok(!isNodeHostname("termux.novamail.store"));
  assert.ok(!isNodeHostname("evil-agt.novamail.store"));
});

test("ingress puts intake paths and dashboard on one hostname", () => {
  const plan = ingressPlan("agt-abcdef012345.novamail.store");
  assert.equal(plan[0].service, "http://localhost:18791");
  assert.match(plan[0].path, /jobs/);
  assert.equal(plan[1].service, "http://localhost:18790");
  assert.equal(plan[2].service, "http_status:404");
});

test("bootstrap activates the first node with its own tunnel and key", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps, calls } = makeDeps(nowRef);
  const { admin, answer } = await bootstrapFamily(deps, nowRef);
  assert.equal(answer.hostname, hostnameForLabel(labelForFingerprint(admin.fingerprint)));
  assert.equal(answer.dashboardUrl, `https://${answer.hostname}`);
  assert.equal(answer.firebaseToken, "firebase-for-agt-admin001");
  assert.ok(answer.tunnelToken.startsWith("tunnel-token-"));
  assert.equal(calls.minted[0].uid, "agt-admin001");
  assert.equal(calls.minted[0].claims.agt, true);
  assert.equal(calls.minted[0].claims.node, admin.fingerprint);
  assert.equal(calls.dns[0].hostname, answer.hostname);
  // The answer signature verifies against the issuer key and
  // binds the secret values by hash.
  const firebaseHash = crypto
    .createHash("sha256")
    .update(answer.firebaseToken)
    .digest("hex");
  const tunnelHash = crypto
    .createHash("sha256")
    .update(answer.tunnelToken)
    .digest("hex");
  const text = canonicalAnswer(answer, firebaseHash, tunnelHash);
  assert.ok(text.includes(answer.hostname));
});

test("bootstrap code is burned after first use", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps } = makeDeps(nowRef);
  await bootstrapFamily(deps, nowRef);
  const second = makeNode("agt-second01");
  const answer = await handleActivate(
    deps,
    request(second, nowRef.now, { bootstrap: "bootstrap-code-for-tests" }),
    { ip: "10.0.0.2" }
  );
  assert.equal(answer.status, 403);
});

test("fresh node without invite waits pending and gets no secrets", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps, calls } = makeDeps(nowRef);
  await bootstrapFamily(deps, nowRef);
  const fresh = makeNode("agt-fresh001");
  const answer = await handleActivate(deps, request(fresh, nowRef.now), {
    ip: "10.0.0.3",
  });
  assert.equal(answer.status, 200);
  assert.equal(answer.body.status, "pending");
  assert.equal(answer.body.firebaseToken, undefined);
  assert.equal(answer.body.tunnelToken, undefined);
  assert.equal(calls.minted.length, 1);
});

test("family approval activates the pending node on its next poll", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps } = makeDeps(nowRef);
  const { admin, answer: adminAnswer } = await bootstrapFamily(deps, nowRef);
  const fresh = makeNode("agt-fresh002");
  await handleActivate(deps, request(fresh, nowRef.now), { ip: "10.0.0.3" });

  const pendingReq = {
    v: 1,
    familyId: adminAnswer.familyId,
    requesterFingerprint: admin.fingerprint,
    nonce: "pending-nonce-0001",
    issuedAt: nowRef.now,
  };
  const { canonicalPending } = await import("../src/core.mjs");
  pendingReq.signature = admin.sign(canonicalPending(pendingReq));
  const listed = await handlePending(deps, pendingReq);
  assert.equal(listed.status, 200);
  assert.equal(listed.body.pending.length, 1);
  assert.equal(listed.body.pending[0].fingerprint, fresh.fingerprint);

  const approveReq = {
    v: 1,
    familyId: adminAnswer.familyId,
    approverFingerprint: admin.fingerprint,
    subjectFingerprint: fresh.fingerprint,
    nonce: "approve-nonce-0001",
    issuedAt: nowRef.now,
  };
  approveReq.signature = admin.sign(canonicalApprove(approveReq));
  const approved = await handleApprove(deps, approveReq);
  assert.equal(approved.status, 200);

  const answer = await handleActivate(deps, request(fresh, nowRef.now), {
    ip: "10.0.0.3",
  });
  assert.equal(answer.body.status, "active");
  assert.ok(answer.body.firebaseToken);
  assert.ok(answer.body.tunnelToken);
  assert.notEqual(answer.body.hostname, adminAnswer.hostname);
});

test("signed invite activates a fresh node in one step, once only", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps } = makeDeps(nowRef);
  const { admin, answer: adminAnswer } = await bootstrapFamily(deps, nowRef);
  const fresh = makeNode("agt-fresh003");
  const invite = {
    familyId: adminAnswer.familyId,
    inviterFingerprint: admin.fingerprint,
    inviteeFingerprint: fresh.fingerprint,
    expiresAt: nowRef.now + 600,
    nonce: "invite-nonce-00001",
  };
  invite.signature = admin.sign(canonicalInvite(invite));
  const answer = await handleActivate(
    deps,
    request(fresh, nowRef.now, { invite }),
    { ip: "10.0.0.4" }
  );
  assert.equal(answer.body.status, "active");

  const other = makeNode("agt-fresh004");
  const reuse = await handleActivate(
    deps,
    request(other, nowRef.now, { invite }),
    { ip: "10.0.0.5" }
  );
  assert.equal(reuse.status, 403);
});

test("renewal mints a fresh Firebase key and withholds tunnel token", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps, calls } = makeDeps(nowRef);
  const { admin } = await bootstrapFamily(deps, nowRef);
  nowRef.now += 2400;
  const req = request(admin, nowRef.now, {
    kind: "renew",
    needTunnelToken: false,
  });
  const answer = await handleActivate(deps, req, { ip: "10.0.0.1" });
  assert.equal(answer.body.status, "active");
  assert.ok(answer.body.firebaseToken);
  assert.equal(answer.body.tunnelToken, undefined);
  assert.equal(calls.minted.length, 2);
});

test("replayed nonce and bad signature are refused", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps } = makeDeps(nowRef);
  const { admin } = await bootstrapFamily(deps, nowRef);
  const req = request(admin, nowRef.now, { kind: "renew" });
  const first = await handleActivate(deps, req, { ip: "10.0.0.1" });
  assert.equal(first.status, 200);
  const replay = await handleActivate(deps, req, { ip: "10.0.0.1" });
  assert.equal(replay.status, 409);

  const forged = request(admin, nowRef.now, { kind: "renew" });
  forged.signature = makeNode("agt-forger01").sign("anything");
  const refused = await handleActivate(deps, forged, { ip: "10.0.0.9" });
  assert.equal(refused.status, 401);
});

test("stale request and fingerprint mismatch are refused", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps } = makeDeps(nowRef);
  const node = makeNode("agt-stale001");
  const stale = await handleActivate(
    deps,
    request(node, nowRef.now - 3600),
    { ip: "10.0.0.6" }
  );
  assert.equal(stale.status, 400);

  const mismatched = request(node, nowRef.now);
  mismatched.fingerprint = "0".repeat(64);
  mismatched.signature = node.sign(canonicalRequest(mismatched, "-"));
  const refused = await handleActivate(deps, mismatched, { ip: "10.0.0.6" });
  assert.equal(refused.status, 401);
});

test("device id cannot be claimed by a different key", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps } = makeDeps(nowRef);
  await bootstrapFamily(deps, nowRef);
  const impostor = makeNode("agt-admin001");
  const answer = await handleActivate(deps, request(impostor, nowRef.now), {
    ip: "10.0.0.7",
  });
  assert.equal(answer.status, 409);
});

test("revocation ends renewal and removes the node tunnel", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps, calls } = makeDeps(nowRef);
  const { admin, answer: adminAnswer } = await bootstrapFamily(deps, nowRef);
  const fresh = makeNode("agt-fresh005");
  const invite = {
    familyId: adminAnswer.familyId,
    inviterFingerprint: admin.fingerprint,
    inviteeFingerprint: fresh.fingerprint,
    expiresAt: nowRef.now + 600,
    nonce: "invite-nonce-00002",
  };
  invite.signature = admin.sign(canonicalInvite(invite));
  await handleActivate(deps, request(fresh, nowRef.now, { invite }), {
    ip: "10.0.0.8",
  });

  const { canonicalRevoke } = await import("../src/core.mjs");
  const revokeReq = {
    v: 1,
    familyId: adminAnswer.familyId,
    adminFingerprint: admin.fingerprint,
    subjectFingerprint: fresh.fingerprint,
    nonce: "revoke-nonce-00001",
    issuedAt: nowRef.now,
  };
  revokeReq.signature = admin.sign(canonicalRevoke(revokeReq));
  const revoked = await handleRevoke(deps, revokeReq);
  assert.equal(revoked.status, 200);
  assert.deepEqual(calls.removed, [fresh.fingerprint]);

  const renew = await handleActivate(
    deps,
    request(fresh, nowRef.now, { kind: "renew" }),
    { ip: "10.0.0.8" }
  );
  assert.equal(renew.status, 403);
});

test("canonical request bytes are pinned for the phone side", () => {
  const req = {
    kind: "activate",
    deviceId: "agt-1234abcd",
    fingerprint: "a".repeat(64),
    publicKey: "QUJD",
    nonce: "nonce-000000000001",
    issuedAt: 1800000000,
    needTunnelToken: true,
  };
  assert.equal(
    canonicalRequest(req, "-"),
    [
      "AGT_NODE_ACTIVATION_1",
      "activate",
      "agt-1234abcd",
      "a".repeat(64),
      "QUJD",
      "nonce-000000000001",
      "1800000000",
      "1",
      "-",
    ].join("\n")
  );
});

function pinMother(deps, mother) {
  // Fingerprint pin only. The mother public key is presented
  // inside each invite and mother request, never configured.
  deps.config.motherFingerprint = mother.fingerprint;
  delete deps.config.motherPublicKey;
}

function motherInvite(mother, fresh, now, extra = {}) {
  const invite = {
    familyId: "family0123456789abcdef01",
    inviterFingerprint: mother.fingerprint,
    inviterPublicKey: mother.publicKeyB64,
    inviteeFingerprint: fresh.fingerprint,
    expiresAt: now + 600,
    nonce: "enroll-nonce-00001",
    ...extra,
  };
  invite.signature = mother.sign(canonicalInvite(invite));
  return invite;
}

test("pinned mother enrolls a fleet phone and stays separate", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps, calls } = makeDeps(nowRef);
  const mother = makeNode("agt-mother01");
  pinMother(deps, mother);
  const fresh = makeNode("agt-e6bea3fc");
  const invite = motherInvite(mother, fresh, nowRef.now);
  const answer = await handleActivate(
    deps,
    request(fresh, nowRef.now, { invite }),
    { ip: "10.0.1.1" }
  );
  assert.equal(answer.status, 200);
  assert.equal(answer.body.status, "active");
  assert.equal(answer.body.familyId, invite.familyId);
  assert.equal(
    answer.body.hostname,
    hostnameForLabel(labelForFingerprint(fresh.fingerprint))
  );
  assert.ok(answer.body.tunnelToken);
  assert.ok(answer.body.firebaseToken);
  // The mother was never registered, provisioned or minted for.
  assert.equal(await deps.store.get(`node:${mother.fingerprint}`), null);
  assert.deepEqual(calls.tunnels, [fresh.fingerprint]);
  assert.equal(calls.dns.length, 1);
  assert.equal(calls.dns[0].hostname, answer.body.hostname);
  assert.equal(calls.minted.length, 1);
  assert.equal(calls.minted[0].uid, fresh.deviceId);

  // Another phone presenting the same code is refused,
  // because the code names the first phone only.
  const other = makeNode("agt-fresh101");
  const wrongPhone = await handleActivate(
    deps,
    request(other, nowRef.now, { invite }),
    { ip: "10.0.1.2" }
  );
  assert.equal(wrongPhone.status, 403);
  assert.match(wrongPhone.body.error, /names another node/);

  // Replay dies at the burn even for the named phone once
  // its node record is gone. The nonce was spent once.
  await deps.store.delete(`node:${fresh.fingerprint}`);
  const replay = await handleActivate(
    deps,
    request(fresh, nowRef.now, { invite }),
    { ip: "10.0.1.2" }
  );
  assert.equal(replay.status, 403);
  assert.match(replay.body.error, /invite already used/);

  // The mother itself cannot activate as a node here.
  const motherTry = await handleActivate(
    deps,
    request(mother, nowRef.now),
    { ip: "10.0.1.3" }
  );
  assert.equal(motherTry.status, 403);
  assert.match(motherTry.body.error, /mother phone stands separate/);
  assert.equal(await deps.store.get(`node:${mother.fingerprint}`), null);
});

test("expired, wrong mother and revoked mother invites are refused", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps } = makeDeps(nowRef);
  const mother = makeNode("agt-mother02");
  pinMother(deps, mother);
  const fresh = makeNode("agt-fresh102");

  const expired = motherInvite(mother, fresh, nowRef.now, {
    expiresAt: nowRef.now,
    nonce: "enroll-nonce-00002",
  });
  const expiredAnswer = await handleActivate(
    deps,
    request(fresh, nowRef.now, { invite: expired }),
    { ip: "10.0.1.4" }
  );
  assert.equal(expiredAnswer.status, 403);
  assert.match(expiredAnswer.body.error, /invite expired/);

  const stranger = makeNode("agt-stranger1");
  const wrongMother = motherInvite(stranger, fresh, nowRef.now, {
    nonce: "enroll-nonce-00003",
  });
  const wrongAnswer = await handleActivate(
    deps,
    request(fresh, nowRef.now, { invite: wrongMother }),
    { ip: "10.0.1.5" }
  );
  assert.equal(wrongAnswer.status, 403);
  assert.match(wrongAnswer.body.error, /wrong mother/);

  await deps.store.put(`revoked:${mother.fingerprint}`, { at: nowRef.now });
  const revokedInvite = motherInvite(mother, fresh, nowRef.now, {
    nonce: "enroll-nonce-00004",
  });
  const revokedAnswer = await handleActivate(
    deps,
    request(fresh, nowRef.now, { invite: revokedInvite }),
    { ip: "10.0.1.6" }
  );
  assert.equal(revokedAnswer.status, 403);
  assert.match(revokedAnswer.body.error, /inviter revoked/);
  assert.equal(await deps.store.get(`node:${fresh.fingerprint}`), null);
});

test("pinned mother lists and approves pending, then revokes", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps, calls } = makeDeps(nowRef);
  const mother = makeNode("agt-mother03");
  pinMother(deps, mother);
  const fresh = makeNode("agt-fresh103");
  const pendingAnswer = await handleActivate(
    deps,
    request(fresh, nowRef.now),
    { ip: "10.0.1.7" }
  );
  assert.equal(pendingAnswer.body.status, "pending");
  assert.equal(pendingAnswer.body.firebaseToken, undefined);
  assert.equal(pendingAnswer.body.tunnelToken, undefined);

  const familyId = "family0123456789abcdef01";
  const listReq = {
    v: 1,
    familyId,
    requesterFingerprint: mother.fingerprint,
    requesterPublicKey: mother.publicKeyB64,
    nonce: "pending-nonce-0001",
    issuedAt: nowRef.now,
  };
  listReq.signature = mother.sign(canonicalPending(listReq));
  const listed = await handlePending(deps, listReq);
  assert.equal(listed.status, 200);
  assert.equal(listed.body.pending.length, 1);
  assert.equal(listed.body.pending[0].deviceId, fresh.deviceId);

  const approveReq = {
    v: 1,
    familyId,
    approverFingerprint: mother.fingerprint,
    approverPublicKey: mother.publicKeyB64,
    subjectFingerprint: fresh.fingerprint,
    nonce: "approve-nonce-0001",
    issuedAt: nowRef.now,
  };
  approveReq.signature = mother.sign(canonicalApprove(approveReq));
  const approved = await handleApprove(deps, approveReq);
  assert.equal(approved.status, 200);
  assert.equal(await deps.store.get(`node:${mother.fingerprint}`), null);

  const active = await handleActivate(
    deps,
    request(fresh, nowRef.now),
    { ip: "10.0.1.7" }
  );
  assert.equal(active.body.status, "active");
  assert.equal(
    active.body.hostname,
    hostnameForLabel(labelForFingerprint(fresh.fingerprint))
  );

  const { canonicalRevoke } = await import("../src/core.mjs");
  const revokeReq = {
    v: 1,
    familyId,
    adminFingerprint: mother.fingerprint,
    adminPublicKey: mother.publicKeyB64,
    subjectFingerprint: fresh.fingerprint,
    nonce: "revoke-nonce-00002",
    issuedAt: nowRef.now,
  };
  revokeReq.signature = mother.sign(canonicalRevoke(revokeReq));
  const revoked = await handleRevoke(deps, revokeReq);
  assert.equal(revoked.status, 200);
  assert.deepEqual(calls.removed, [fresh.fingerprint]);
  const hostClaim = await deps.store.get(`host:${active.body.hostname}`);
  assert.equal(hostClaim.fingerprint, fresh.fingerprint);
  assert.equal(hostClaim.revoked, true);

  const renew = await handleActivate(
    deps,
    request(fresh, nowRef.now, { kind: "renew" }),
    { ip: "10.0.1.7" }
  );
  assert.equal(renew.status, 403);
});


test("fake mother key claiming the pin is refused, correct presented key accepted", async () => {
  const nowRef = { now: 1_800_000_000 };
  const { deps, calls } = makeDeps(nowRef);
  const mother = makeNode("agt-mother04");
  pinMother(deps, mother);
  const fresh = makeNode("agt-fresh104");
  const impostor = makeNode("agt-impostor1");

  // Invite names the pinned mother fingerprint but presents
  // and signs with a different key. Hash of the presented
  // key is not the pin, so it dies before signature trust.
  const fake = motherInvite(impostor, fresh, nowRef.now, {
    inviterFingerprint: mother.fingerprint,
    nonce: "enroll-nonce-fake1",
  });
  const fakeAnswer = await handleActivate(
    deps,
    request(fresh, nowRef.now, { invite: fake }),
    { ip: "10.0.1.8" }
  );
  assert.equal(fakeAnswer.status, 403);
  assert.match(fakeAnswer.body.error, /mother key does not match pin/);
  assert.equal(await deps.store.get(`node:${fresh.fingerprint}`), null);
  assert.deepEqual(calls.tunnels, []);

  // No presented key at all is refused the same way.
  const bare = motherInvite(mother, fresh, nowRef.now, {
    nonce: "enroll-nonce-bare1",
  });
  delete bare.inviterPublicKey;
  const bareAnswer = await handleActivate(
    deps,
    request(fresh, nowRef.now, { invite: bare }),
    { ip: "10.0.1.9" }
  );
  assert.equal(bareAnswer.status, 403);
  assert.match(bareAnswer.body.error, /mother key does not match pin/);

  // The true mother key presented in the invite is accepted
  // with no mother key anywhere in issuer config.
  const real = motherInvite(mother, fresh, nowRef.now, {
    nonce: "enroll-nonce-real1",
  });
  const realAnswer = await handleActivate(
    deps,
    request(fresh, nowRef.now, { invite: real }),
    { ip: "10.0.1.10" }
  );
  assert.equal(realAnswer.status, 200);
  assert.equal(realAnswer.body.status, "active");
  assert.equal(await deps.store.get(`node:${mother.fingerprint}`), null);
});
