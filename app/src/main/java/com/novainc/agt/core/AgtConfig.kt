package com.novainc.agt.core

import com.novainc.agt.BuildConfig

/**
 * Fixed endpoints for the three legs, plus the client config that CI
 * injects from GitHub repo secrets at build time (BuildConfig). The
 * baked Cloudflare tunnel token is the owner Redmi tunnel identity
 * and TunnelIdentity lets only the redmi10c owner flavor use it: a
 * Universal node runs its own activated tunnel or waits. There is
 * no Settings override and nothing to paste by hand.
 */
object AgtConfig {
    const val SUPABASE_URL = "https://ktbyxyzbqfdhmedkrmpb.supabase.co"
    // From CI secret SUPABASE_ANON_KEY via BuildConfig. An empty value
    // (local build without the secret) makes the Supabase leg report
    // "not configured" instead of guessing a key.
    val SUPABASE_ANON_KEY: String = BuildConfig.SUPABASE_ANON_KEY
    // From CI secret TUNNEL_TOKEN via BuildConfig: the Cloudflare
    // tunnel token for TUNNEL_HOSTNAME. This is the owner Redmi
    // tunnel identity and its routes, baked in so the owner phone
    // connects on first launch with zero setup. It is usable only
    // in the redmi10c owner flavor: TunnelIdentity gates every
    // read, and a Universal node runs only the tunnel activation
    // issued to itself, never this shared one.
    val TUNNEL_TOKEN: String = BuildConfig.TUNNEL_TOKEN
    // The Phoenix Ed25519 public key (raw 32 bytes, base64, no padding).
    // A public key is not a secret, so it ships inside the app: every
    // signed job verifies against it out of the box, including the
    // firebase_token delivery, with no pairing step gating setup.
    // Pairing can still store the same key per device; verification
    // falls back to this baked key whenever nothing is stored.
    const val PHOENIX_PUBLIC_KEY = "AMW5c64fBaSMK4Tp7sL1qu/J1hIAlzvVKbr0TOu9mrw"
    const val FIREBASE_RTDB_URL = "https://agentlink-84609-default-rtdb.firebaseio.com"
    // Web API key of the same Firebase project: public client config,
    // used only to exchange the Phoenix-minted custom token for an ID
    // token at the Identity Toolkit endpoint.
    const val FIREBASE_API_KEY = "AIzaSyDk9Ic4pbQglf0kyIBa_oLGmu5iHbnWFFI"
    // The shared legacy hostname of the owner Redmi tunnel.
    // Same gate as TUNNEL_TOKEN: redmi10c flavor only, through
    // TunnelIdentity. A Universal node answers only as its own
    // activated node hostname, or waits with no hostname.
    const val TUNNEL_HOSTNAME = "termux.novamail.store"
    // Node activation through the mother gate office. The
    // gate office runs inside the mother AGT and fleet
    // phones reach it through the existing mother tunnel
    // at this hostname. The client appends the fleet
    // paths for activate, renew, approve, pending and
    // revoke. There is no hosted activation service and
    // no separate activation address to set up. The
    // mother signs every answer with the mother identity.
    // A fleet phone learns the mother public key from
    // its enrollment code, stores it in settings, and
    // verifies every answer against that stored key.
    // The Cloudflare limited token and the Firebase
    // service account are entered on the mother phone
    // and stored encrypted there. They never ship in
    // the APK and no mother public key ships in it.
    const val ACTIVATION_BASE_URL = "https://agt.novamail.store"
    // The arm64 Linux bootstrap ships inside the APK as a
    // single asset (the armv7 pack downloads, see the signed
    // manifest below):
    // a zip of native bionic binaries cross-compiled for this app's
    // own prefix (bash, busybox, libncurses; see NativeLinux and
    // report section 16), staged into assets by the build from the
    // repo's native-bootstrap directory and verified there against
    // the sha256 below. It replaces the old Debian rootfs bundle
    // entirely (101 MB, the tree the proot guest used to run
    // from): the download the owner pays for shrank by roughly
    // the rootfs's whole size. The installed
    // bundle's version is recorded in the settings' rootfsVersion
    // field, whose name predates the change.
    const val BOOTSTRAP_ASSET = "bootstrap-aarch64.zip"
    const val BOOTSTRAP_SHA256 = "b3ec7218caf34d6234879f4d493b0a4eb766f9f6e568c7f2d0b2f81689864cd4"
    // BOOTSTRAP_VERSION must change every time the zip's contents
    // change: NativeLinux.isInstalled() trusts the recorded version
    // and skips extraction when it matches, so a new zip under an
    // old version string never lands on an updated phone (proven
    // the hard way on v1.6.15: the pin moved, the version did not,
    // and python/git stayed inside the APK). The phase harness pins
    // this string together with the sha so the pair cannot drift.
    const val BOOTSTRAP_VERSION = "agt-bootstrap-v7"
    // Signed bootstrap manifest for the per CPU download
    // road (core/BootstrapDownload.kt). Arm64 installs from
    // the bundled asset exactly as before; the armv7 pack
    // downloads once from this manifest. The manifest must
    // carry an Ed25519 signature verifiable against
    // BOOTSTRAP_MANIFEST_PUBLIC_KEY and one entry per CPU
    // with its sha256 pin and the version this build
    // installs (BOOTSTRAP_VERSION, same string for the
    // armv7 pack entry), or the app refuses it whole.
    const val BOOTSTRAP_MANIFEST_URL =
        "https://raw.githubusercontent.com/kilomene/Agt/" +
            "feature/deploy-platform/packages/packs/" +
            "bootstrap-manifest.json"
    // The pkg signing key public half, the same value
    // packages/repo/trusted.pub carries and the bootstrap
    // etc/agt-pkg/trusted.pub carries. This key signs the
    // bootstrap manifest and the package repo. It is NOT
    // the Phoenix job key: PHOENIX_PUBLIC_KEY above keeps
    // verifying signed jobs exactly as before, and this
    // key verifies nothing else.
    const val BOOTSTRAP_MANIFEST_PUBLIC_KEY =
        "0iTXKy24NViwaVYb9hIml/Z8WP+LpbQ0WSsxe+lWIh0="
    // The NovaBase desk ships inside the APK as one compressed
    // bundle asset: NovaBase v0.1.10 Linux ARM64 from the official
    // release, verified against the release checksums file and
    // its Sigstore provenance, with its start and setup scripts,
    // migrations and hook. It replaces the v0.1.9 desk bundle and
    // runs the v0.1.10 quiet profile. The data directory keeps
    // the pb_data name NovaBase itself uses, so existing desk
    // rows migrate in place, and the v0.1.10 release carries no
    // schema migration, so the old bundle can reopen the same
    // data on rollback. The desk supervisor
    // verifies this pin before extracting a single file, the same
    // discipline the Linux bootstrap uses. The version string must
    // change whenever the bundle contents change, for the same
    // reason BOOTSTRAP_VERSION must: an installed bundle is trusted
    // by its recorded version, so a new bundle under an old version
    // would never replace the old one on an updated phone.
    const val DESK_BUNDLE_ASSET = "desk.bundle"
    const val DESK_BUNDLE_SHA256 =
        "2afcbf290a3f95509052f3b6980f8a7bd43baf70284b45a1a349bf5464cd739f"
    // The armv7 desk bundle, staged into universal flavor
    // assets by CI as its own asset so the arm64 bundle and
    // pin above stay byte for byte untouched, and the
    // redmi10c APK never carries it. CI assembles it
    // deterministically from the tracked desk.bundle
    // entries with only the novabase binary swapped for
    // the official NovaBase v0.1.10 linux_armv7 binary
    // (release zip sha256 pinned in the workflow). The
    // bundle pin below was reproduced twice locally, once
    // by the exact assembly block CI runs. If CI ever
    // prints a different bundle sha, that is zlib drift to
    // investigate before any phone sees the build, never
    // a pin to update blindly.
    const val DESK_BUNDLE_ARMV7_ASSET = "desk-armv7.bundle"
    const val DESK_BUNDLE_ARMV7_SHA256 =
        "5cfd4c09d6c84f6a98f2e2a35dac732fa187589e7b3b75344a1f267bf0543b23"
    const val DESK_BUNDLE_VERSION = "novabase-0.1.10-desk-v1"
    const val DESK_BASE_URL = "http://127.0.0.1:18090"
    // The dashboard's web server (deploy platform, item 15):
    // a plain socket HTTP server inside the app, bound to
    // loopback on this port. 18790 is chosen clear of the
    // desk (18090), the watch gate (18788) and every template
    // port, high and fixed so the tunnel ingress Phoenix
    // wires for agt.novamail.store can name it exactly. The
    // server binds loopback only; the tunnel is the public
    // door, and the password gate is the lock on it.
    const val DASHBOARD_PORT = 18790
    // The desk intake door: a plain socket HTTP server inside
    // the app, bound to loopback on this port, through which
    // Phoenix delivers signed jobs and signed feature specs
    // into the desk and reads job results and host telemetry
    // back. 18791 is chosen clear of the desk (18090), the
    // dashboard (18790) and the watch gate (18788). The server
    // binds loopback only; the tunnel is the public door, and
    // the Ed25519 signature gate is the lock on it. There is
    // no password and no session on this door: every request
    // carries its own signature, verified against the main
    // agent's key, exactly as the job plane has always worked.
    const val INTAKE_PORT = 18791
}
