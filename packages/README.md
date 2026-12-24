# AGT Packages

Signed packages for the AGT native prefix at
`/data/data/com.novainc.agt/files/usr`. Packages is internal
core wired into AGT, Termux shape: bootstrap archive inside the
APK extracts into the app prefix in the Android sandbox, shell
is inbuilt native bash, home and usr are wired together, and
repository packages install into that same prefix. Not an add
on, not a deployment, not on and off. The surface ships as a
signed FeatureHost spec section inside the APK Extension
screen, after Library and before Display. Extension is entry
point only. Terminal does the real package work. Alpine,
Ubuntu and Debian run through proot inside app storage, proot
interception only in the distro layer, native layer has no
fake anything. No APK layout change, no dashboard Packages
section, no mobile redesign, no new mobile navigation.

## Roads

* Engine: `packages/pkg` in `usr/libexec/agt-pkg/engine.py`,
  reached through core wrapper `usr/bin/pkg`. Same shape for
  `agt-distro` and `agt-shell-setup`: wrapper in prefix bin,
  engine in prefix libexec. Bootstrap v7 inside the APK carries
  pkg, apt, dpkg, pip entry, python, node, proot, agt-distro,
  shell profile, trusted key, channel and sources for fresh
  installs. Bootstrap upgrade merges into the live prefix and
  preserves installed packages, dpkg status, home, deployments,
  settings and deliberate stops. The old Packages add on zip is
  now only a legacy migration shim whose wrappers exec the
  prefix engines. Core PATH is prefix bin first in app console,
  web terminal and command jobs.
* Distro layer: `packages/agt-distro` installs Alpine, Ubuntu and
  Debian arm64 rootfs archives from pinned official or image
  sources with sha256 refusal, isolated storage under AGT home,
  proot fake root, explicit `/home/agt` bind, DNS, backup,
  restore, remove and proof commands. Native AGT remains the
  Termux style layer. Distro package managers run inside proot.
  Proot payload is Termux fork 5.1.107.95 with Homedroid Android
  patches, because upstream proot 5.3.0 killed Ubuntu and Debian
  glibc guests with signal 31 and Alpine apk returned Operation
  not permitted on this phone. Seccomp acceleration stays enabled:
  PROOT_NO_SECCOMP made guest external commands exit 255 here.
* Shell layer: `packages/shell/agt-profile.sh` plus
  `agt-shell-setup` wire persistent history, native or distro
  prompt context, aliases, color, PATH, MANPATH, editor, UTF8,
  completion for pkg, apt, dpkg, pip, agt-distro and git, job
  control through bash, resize handling and command not found
  guidance into home profile files idempotently.
* Catalog scale: `packages/catalog-queue.json` is the recipe
  queue ledger. Queue names are not catalog claims. A name is
  catalog only when a package definition exists and the signed
  index carries it. Failed recipes keep exact blocker text.
  OpenSSH is unavailable in this build.
* Index: `packages/repo`, signed Release plus Packages index,
  stable channel, served from the GitHub branch raw road at zero
  dollar cost. The trusted public key ships in bootstrap and in
  the `agt-pkg` package at `etc/agt-pkg/trusted.pub`. The signing seed lives outside the repo
  in a mode 600 file and belongs in repo secrets for CI signing.
* Spec: `packages/spec/packages-feature.json`, generated from the
  package defs by `tools/packages/build_feature.py` and placed by
  `tools/packages/build_spec.py` as one open Packages collapsible
  inside the existing Extension screen, plus the same nodes as the
  packages feature. Tabs, other screens, existing Extension nodes
  and older features stay identical and in order. The section shows
  internal core status, opens the terminal or dashboard
  terminal, builds exact copy commands from a catalog picker, copies
  whole index and Python commands
  with no add on requirement, and labels the base catalog as an
  index snapshot with the terminal command to verify live. Rollback
  is a higher spec version carrying the older body, or the same body
  with the packages feature disabled and the Extension section
  removed by the builder road.
* Builder: `tools/packages/build_repo.py` builds deterministic
  `.deb` files, the Packages index and the signed Release.
  `tools/packages/build_bootstrap.py` rebuilds bootstrap v7 with internal core. `tools/packages/build_addon.py` builds only the legacy migration shim zip.

## Safety shape

* Every install verifies the index signature, the Packages
  checksum inside the signed Release, and each `.deb` size and
  sha256 before anything changes.
* Dependencies resolve with alternatives, version constraints,
  conflicts and Provides. File conflicts with other packages
  refuse before mutation.
* A transaction snapshots every file it will touch plus the dpkg
  status and info database, writes a journal, and rolls back on
  any failure including maintainer script failure and command
  proof failure. Interrupted work recovers on the next run or
  through `pkg repair`.
* Protected core removal is refused by default because it can
  break pkg, shell or distro tools. Owner override is explicit:
  `pkg --allow-protected-core remove NAME`, shown in the plan.
  Package payloads cannot write package state, the dpkg database,
  trusted key or owner policy, and every payload path is confined
  to the prefix, so deployment folders, NovaBase data and
  dashboard state are out of reach of payload files. Maintainer
  scripts are not name blocked. Signed index, checksum, plan
  prompt, receipt and rollback govern them. Owner policy is
  `pkg config maintainer-scripts prompt`, `allow` or `deny`.
  Plan lines name maintainer scripts before confirmation.
* User apt sources are owner controlled with `pkg source-add`,
  `pkg source-list` and `pkg source-remove`. Native AGT is
  bionic, so glibc Debian or Ubuntu binaries usually will not
  run in the native layer. That is compatibility truth, not a
  block. Use `agt-distro login debian` or `ubuntu` for distro
  apt packages. Pip indexes, Alpine apk repositories and distro
  apt repositories remain open roads.
* App console and dashboard terminal spawn the same native login
  bash, same home, same environment builder and same PTY road.
  Root cause found: bootstrap `etc/profile` replaced spawn PATH
  with prefix bin plus system paths, dropping addons bin, runtime
  bins and home local bin. Web terminal worked after home profile
  manually prepended addons bin. App console keeper sessions also
  stay alive across profile or package changes, while dashboard
  sessions close on disconnect or idle, so a stale app session can
  keep old PATH and command hash after web terminal is fresh.
  Fix: `agt-shell` package installs a new prefix `etc/profile`
  that preserves spawn entries and normalizes PATH as prefix
  bin, home local bin, home bin, then runtime, add on and
  system entries. NativeLinux spawn environment uses the same
  order. Home shell profile does the same normalization and
  clears command hash. Parity reset inside an already open
  app console is `hash -r; exec bash -l`.
  PTY resize is wired from app console size changes and the
  dashboard terminal page through ShellSession to the native
  pty window size, remembered across keeper restarts.
* One lock serializes package work and the engine lowers its own
  priority, so installs cannot starve the supervisor, tunnel,
  dashboard or NovaBase.
* Command proof runs before success is reported. Receipts land
  in `var/lib/agt-pkg/receipts`, the log in `var/log/agt-pkg.log`,
  and the shared queue file backs `pkg queue` cancel and retry.

## Catalog snapshot 24 Dec 2026

78 signed native packages. The 24 Dec batch added ripgrep
14.1.1, fd 10.2.0, bat 0.27.0, eza 0.23.5 without git support
because libgit2 is not in the catalog, redis 7.4.2 with a weak
glob fallback for bionic API 26, bind-tools 9.20.32 with dig,
host, nslookup, delv and nsupdate and no named server, cmake
3.31.12, golang 1.27.5 with test fixtures, api check files and
the optional vet, fix, cover and preprofile tool binaries
trimmed for phone size, and perl
5.42.3 built through a canned config.sh cross method with core
XS modules. Batch 1 added tree, less, nano, grep,
sed, gawk, diffutils, findutils, which, tar, gzip, make, wget,
libevent, tmux, htop, rsync, zsh, zip, unzip, file, pkg-config,
procps, netcat-openbsd, coreutils, vim, ruby, fish and iputils
to the earlier base:
agt-pkg, agt-distro, agt-shell, proot, bash, busybox, git,
nodejs, openssl, sqlite, ncurses, iconv, ca-certificates,
python 3.12.10 with pip and venv, curl 8.14.1, jq 1.7.1,
dpkg 1.22.22, apt 3.0.4 and library packages.

Recipes and manifests live in `packages/recipes`. Stage trees are
build output and stay out of git through `packages/.gitignore`.
Python, curl, bash, busybox, git and nodejs payloads come from
the proven bootstrap tree built for this prefix. Other tools are
cross compiled with the Android NDK against bionic from official
upstream sources. No Termux deb is lifted and no payload may
carry the Termux prefix or host build paths. BusyBox package owns
only sh and ash links, real packages replace applet paths, and
removing a real tool restores the BusyBox applet link when
BusyBox remains.

Phone proof 24 Dec 2026: catalog 64 installed count 64, ruby
3.4.5 with gem 3.6.9, fish 4.0.2, iputils 20240905+agt1 and
agt-distro 1.0.4 in prefix. Distro state anchors to owner home
beside the prefix, so agent job, app console and dashboard
terminal see the same guests. Alpine 3.25.1 at 79.8 MB, Ubuntu
Base 24.04.5 at 592.8 MB and Debian 13 trixie at 690.8 MB all
passed package manager update, DNS, HTTPS, Python, pip, git,
curl and jq proof, with one apt source shape and clean exit
back to native bash. Extension spec v28 activated on phone,
v30 published through Supabase, Firebase pointer and intake
with catalog 64 snapshot, activation by phone poll.

Phone proof 24 Dec 2026 phase C: signed index 78 packages on
stable, installed count 69 to 78. ripgrep found needle line,
fd found nested file, bat printed file, eza listed and tree
listed, redis ping PONG with set and get round trip on loopback
then shutdown, dig and nslookup resolved example.com through
1.1.1.1, cmake ctest cpack 3.31.12 with script mode marker,
perl Digest::SHA known abc hash with JSON::PP and
Compress::Zlib, golang 1.27.5 android/arm64 installed.
Extension spec v33 with catalog 78 snapshot published through
Supabase read back, Firebase pointer and intake, activation
by phone poll.

Queue ledger holds 270 names: 78 catalog, 191 queued, 1 failed.
Failed exact blocker: clang. LLVM 23.1.8 clang plus lld is 4903
C++ source files across llvm, clang and lld against about 700
for cmake, which took roughly 18 minutes effective on the build
VM at 1.5 shared CPUs and 6 GB shared memory, projecting well
over two hours plus libLLVM and libclang-cpp link memory, and
the catalog has no libc sysroot headers package so a staged
clang could not compile a hello program with stdio.h on the
phone. NDK clang binaries are x86_64 host tools and no Termux
deb is lifted. The recipe builder stays in
packages/recipes/group-d/build.py for a future batch with a
sysroot package. dnsutils stays queued because bind-tools was
the DNS tools choice for this batch.
That is a scale road, not full Termux parity. Hundreds of recipes
still need automated build cache, dependency closure and phone
proof per package before parity can be claimed.

Real apt and dpkg stand in the prefix and dpkg status is kept
current. Pkg verifies the signed index itself, seeds apt lists
from the verified Packages file so apt-cache policy parses
cleanly, and downloads .deb files through the signed direct road
with size and sha256 checks for the https index. Apt download is
used only when a local file mirror pool exists. Android apt
cannot create /tmp clearsigned temp files, so no Release list
file is seeded and gpgv is not asked to reverify a mirror pkg
already verified with Ed25519. Apt mirror setup creates
preferences, sources, trusted, lists, cache, log and prefix tmp
directories with explicit Dir config.

## Known limits of the spec road

FeatureHost grammar is closed. Capabilities are watch link, XFCE
link and exit info only. There is no shell action, no file write
action, no package action and no web dashboard section action.
The files data source roots are downloads, deployment and agent
only, so it cannot read the prefix. The Extension section therefore
cannot honestly show a live package queue or log and cannot install
with one tap. It can show internal core status, open the terminal, open the
dashboard terminal, pick a catalog package and copy exact commands.
That is the richest honest section the grammar allows without an
APK change.

## Build and test

    python3 tools/packages/build_repo.py keygen --seed PATH
    python3 tools/packages/build_repo.py build \
      --defs packages/defs --repo packages/repo --seed PATH
    python3 tools/packages/build_bootstrap.py
    python3 tools/packages/build_addon.py packages/packages-addon.zip
    python3 tools/packages/build_feature.py
    python3 tools/packages/build_spec.py --base BASE.json \
      --out NEXT.json --device agt-xxxxxxxx
    python3 packages/tests/test_pkg.py
    python3 packages/tests/test_distro_shell.py
    python3 packages/tests/test_core_migration.py
    python3 packages/tests/test_bootstrap_core.py
    python3 tools/packages/catalog_queue.py

Run the repo build twice on first setup so the `agt-pkg`
package carries the generated trusted public key. Later builds
are byte reproducible.
