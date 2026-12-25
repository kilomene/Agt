// AGT node activation issuer, Cloudflare Worker adapter.
//
// The decision logic lives in core.mjs and is proven by socket
// free tests. This file only wires the real services: KV for the
// registry, WebCrypto for Ed25519 and for the Firebase RS256
// mint, and the Cloudflare API for per node tunnels, ingress and
// DNS. Secrets arrive as Worker secrets and are never logged:
//
//   ISSUER_SEED_B64          Ed25519 seed, base64, 32 bytes. Its
//                            public half is baked into the app.
//   FIREBASE_SERVICE_ACCOUNT The service account JSON, whole.
//   CF_API_TOKEN             Token scoped to tunnel edit and DNS
//                            edit on the novamail.store zone.
//   BOOTSTRAP_HASH           SHA-256 hex of the one time code
//                            the first node presents. Burned in
//                            the registry after first use.
//
// Plain vars: CF_ACCOUNT_ID, CF_ZONE_ID, and the mother
// phone fingerprint, MOTHER_FINGERPRINT. Fingerprint only:
// the mother public key is presented inside each signed
// enrollment invite and signed mother request and trusted
// only when its hash equals the pin, so no key value is
// copied by hand. The mother stands separate: it signs
// enrollment invites and approvals without registering as a
// node, so this service never gives it a hostname, tunnel
// or Firebase key and never touches its own tunnel or
// address.
//
// Deploy shape is in README.md beside this folder. Nothing here
// runs until the owner deploys it and the app build carries the
// issuer public key, so the live phone keeps its current roads
// untouched until that deliberate switch.

import {
  handleActivate,
  handleApprove,
  handlePending,
  handleRevoke,
  labelForFingerprint,
} from "./core.mjs";

const encoder = new TextEncoder();

function b64ToBytes(text) {
  const clean = text.replace(/-/g, "+").replace(/_/g, "/");
  const padded = clean + "=".repeat((4 - (clean.length % 4)) % 4);
  const binary = atob(padded);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return bytes;
}

function bytesToB64(bytes) {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary);
}

function bytesToB64Url(bytes) {
  return bytesToB64(bytes)
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");
}

async function sha256hex(text) {
  const digest = await crypto.subtle.digest("SHA-256", encoder.encode(text));
  return [...new Uint8Array(digest)]
    .map((byte) => byte.toString(16).padStart(2, "0"))
    .join("");
}

async function fingerprintOf(publicKeyB64) {
  const digest = await crypto.subtle.digest(
    "SHA-256",
    b64ToBytes(publicKeyB64)
  );
  return [...new Uint8Array(digest)]
    .map((byte) => byte.toString(16).padStart(2, "0"))
    .join("");
}

async function verifyEd25519(publicKeyB64, text, signatureB64) {
  try {
    const raw = b64ToBytes(publicKeyB64);
    const signature = b64ToBytes(signatureB64);
    if (raw.length !== 32 || signature.length !== 64) return false;
    const key = await crypto.subtle.importKey(
      "raw",
      raw,
      { name: "Ed25519" },
      false,
      ["verify"]
    );
    return await crypto.subtle.verify(
      { name: "Ed25519" },
      key,
      signature,
      encoder.encode(text)
    );
  } catch {
    return false;
  }
}

// Ed25519 PKCS8 wrapper around a raw 32 byte seed, the same
// prefix shape the phone identity code already speaks.
const ED25519_PKCS8_PREFIX = new Uint8Array([
  0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70,
  0x04, 0x22, 0x04, 0x20,
]);

async function issuerSigner(seedB64) {
  const seed = b64ToBytes(seedB64);
  if (seed.length !== 32) throw new Error("issuer seed must be 32 bytes");
  const pkcs8 = new Uint8Array(ED25519_PKCS8_PREFIX.length + seed.length);
  pkcs8.set(ED25519_PKCS8_PREFIX);
  pkcs8.set(seed, ED25519_PKCS8_PREFIX.length);
  const key = await crypto.subtle.importKey(
    "pkcs8",
    pkcs8,
    { name: "Ed25519" },
    false,
    ["sign"]
  );
  return async (text) => {
    const signature = await crypto.subtle.sign(
      { name: "Ed25519" },
      key,
      encoder.encode(text)
    );
    return bytesToB64(new Uint8Array(signature));
  };
}

function kvStore(kv) {
  return {
    async get(key) {
      const text = await kv.get(key);
      return text ? JSON.parse(text) : null;
    },
    async put(key, value, ttlSec) {
      const options = ttlSec ? { expirationTtl: Math.max(60, ttlSec) } : {};
      await kv.put(key, JSON.stringify(value), options);
    },
    async delete(key) {
      await kv.delete(key);
    },
    async list(prefix) {
      const listed = await kv.list({ prefix });
      const entries = [];
      for (const item of listed.keys) {
        const text = await kv.get(item.name);
        if (text) entries.push({ key: item.name, value: JSON.parse(text) });
      }
      return entries;
    },
  };
}

async function cfCall(env, method, path, body) {
  const response = await fetch(`https://api.cloudflare.com/client/v4${path}`, {
    method,
    headers: {
      Authorization: `Bearer ${env.CF_API_TOKEN}`,
      "Content-Type": "application/json",
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  const payload = await response.json().catch(() => ({}));
  if (!response.ok || payload.success === false) {
    throw new Error(`cloudflare ${method} ${path} HTTP ${response.status}`);
  }
  return payload.result;
}

function provisioner(env) {
  const account = env.CF_ACCOUNT_ID;
  const zone = env.CF_ZONE_ID;
  return {
    async ensureTunnel(node) {
      if (node.tunnelId) {
        const token = await cfCall(
          env,
          "GET",
          `/accounts/${account}/cfd_tunnel/${node.tunnelId}/token`
        );
        return { tunnelId: node.tunnelId, token, freshToken: false };
      }
      const created = await cfCall(
        env,
        "POST",
        `/accounts/${account}/cfd_tunnel`,
        {
          name: `agt-node-${labelForFingerprint(node.fingerprint)}`,
          config_src: "cloudflare",
        }
      );
      let token = created.token;
      if (!token) {
        token = await cfCall(
          env,
          "GET",
          `/accounts/${account}/cfd_tunnel/${created.id}/token`
        );
      }
      return { tunnelId: created.id, token, freshToken: true };
    },
    async setIngress(tunnelId, ingress) {
      await cfCall(
        env,
        "PUT",
        `/accounts/${account}/cfd_tunnel/${tunnelId}/configurations`,
        { config: { ingress } }
      );
    },
    async ensureDns(hostname, tunnelId) {
      const target = `${tunnelId}.cfargotunnel.com`;
      const existing = await cfCall(
        env,
        "GET",
        `/zones/${zone}/dns_records?type=CNAME&name=${hostname}`
      );
      const record = Array.isArray(existing) ? existing[0] : null;
      const body = {
        type: "CNAME",
        name: hostname,
        content: target,
        proxied: true,
        ttl: 1,
      };
      if (!record) {
        await cfCall(env, "POST", `/zones/${zone}/dns_records`, body);
      } else if (record.content !== target || !record.proxied) {
        // Only a tunnel record for this node hostname shape
        // may be pointed at this node tunnel, for the tunnel
        // recreated case. A record pointing anywhere else is
        // never overwritten by joining or renewal.
        if (!String(record.content || "").endsWith(".cfargotunnel.com")) {
          throw new Error(
            "dns record for node hostname points elsewhere, left untouched"
          );
        }
        await cfCall(
          env,
          "PUT",
          `/zones/${zone}/dns_records/${record.id}`,
          body
        );
      }
    },
    async removeNode(node) {
      // Revocation removes the node tunnel only. The DNS
      // record is left standing, always. Managed DNS is
      // deleted only when the owner personally names the
      // exact deletion, never by this service on its own.
      if (node.tunnelId) {
        await cfCall(
          env,
          "DELETE",
          `/accounts/${account}/cfd_tunnel/${node.tunnelId}`
        ).catch(() => {});
      }
    },
  };
}

async function firebaseMinter(env) {
  const account = JSON.parse(env.FIREBASE_SERVICE_ACCOUNT);
  const pemBody = account.private_key
    .replace("-----BEGIN PRIVATE KEY-----", "")
    .replace("-----END PRIVATE KEY-----", "")
    .replace(/\s+/g, "");
  const key = await crypto.subtle.importKey(
    "pkcs8",
    b64ToBytes(pemBody),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"]
  );
  return async (uid, claims, nowSec) => {
    const header = { alg: "RS256", typ: "JWT" };
    const payload = {
      iss: account.client_email,
      sub: account.client_email,
      aud: "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit",
      iat: nowSec,
      exp: nowSec + 3600,
      uid,
      claims,
    };
    const unsigned =
      bytesToB64Url(encoder.encode(JSON.stringify(header))) +
      "." +
      bytesToB64Url(encoder.encode(JSON.stringify(payload)));
    const signature = await crypto.subtle.sign(
      { name: "RSASSA-PKCS1-v1_5" },
      key,
      encoder.encode(unsigned)
    );
    return {
      token: unsigned + "." + bytesToB64Url(new Uint8Array(signature)),
      expiresAt: nowSec + 3600,
    };
  };
}

async function buildDeps(env) {
  return {
    store: kvStore(env.REGISTRY),
    nowSec: () => Math.floor(Date.now() / 1000),
    config: {
      bootstrapHash: env.BOOTSTRAP_HASH || "",
      motherFingerprint: env.MOTHER_FINGERPRINT || "",
    },
    crypto: {
      verify: verifyEd25519,
      signIssuer: await issuerSigner(env.ISSUER_SEED_B64),
      sha256hex,
      fingerprintOf,
    },
    provision: provisioner(env),
    mintFirebase: await firebaseMinter(env),
  };
}

function jsonAnswer(status, body) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "GET" && url.pathname === "/healthz") {
      return jsonAnswer(200, { ok: true, service: "agt-node-activation" });
    }
    if (request.method !== "POST") return jsonAnswer(405, { error: "POST only" });
    let body;
    try {
      body = await request.json();
    } catch {
      return jsonAnswer(400, { error: "bad json" });
    }
    const deps = await buildDeps(env);
    const ip = request.headers.get("cf-connecting-ip") || "";
    try {
      let result;
      if (url.pathname === "/v1/activate" || url.pathname === "/v1/renew") {
        result = await handleActivate(deps, body, { ip });
      } else if (url.pathname === "/v1/approve") {
        result = await handleApprove(deps, body);
      } else if (url.pathname === "/v1/pending") {
        result = await handlePending(deps, body);
      } else if (url.pathname === "/v1/revoke") {
        result = await handleRevoke(deps, body);
      } else {
        return jsonAnswer(404, { error: "no such road" });
      }
      return jsonAnswer(result.status, result.body);
    } catch (error) {
      // The message names the failing road, never a secret value.
      return jsonAnswer(500, { error: String(error.message || error).slice(0, 160) });
    }
  },
};
