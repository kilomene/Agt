# AGT Packages

Signed packages for the AGT native prefix at
`/data/data/com.novainc.agt/files/usr`, delivered without an APK
change: the engine ships as the Packages add on through the
existing AddonStore road, and the surface ships as a signed
FeatureHost spec section inside the APK Extension screen, after
Library and before Display in the current Extension shape. Terminal does the real package
work. No APK layout change, no dashboard Packages section, no
mobile redesign, no new mobile navigation.

## Roads

* Engine: `packages/pkg`, installed by the add on into the shared
  addons bin directory that already stands first in terminal PATH,
  and also published as the `agt-pkg` package into the prefix.
* Index: `packages/repo`, signed Release plus Packages index,
  stable channel, served from the GitHub branch raw road at zero
  dollar cost. The trusted public key ships in the add on and in
  the `agt-pkg` package. The signing seed lives outside the repo
  in a mode 600 file and belongs in repo secrets for CI signing.
* Spec: `packages/spec/packages-feature.json`, generated from the
  package defs by `tools/packages/build_feature.py` and placed by
  `tools/packages/build_spec.py` as one open Packages collapsible
  inside the existing Extension screen, plus the same nodes as the
  packages feature. Tabs, other screens, existing Extension nodes
  and older features stay identical and in order. The section shows
  live add on status and add on row, opens the terminal or dashboard
  terminal, builds exact copy commands from a catalog picker, copies
  whole index and Python commands, and labels the base catalog as an
  index snapshot with the terminal command to verify live. Rollback
  is a higher spec version carrying the older body, or the same body
  with the packages feature disabled and the Extension section
  removed by the builder road.
* Builder: `tools/packages/build_repo.py` builds deterministic
  `.deb` files, the Packages index and the signed Release.
  `tools/packages/build_addon.py` builds the add on zip.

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
* Protected core packages cannot be removed. Package payloads
  cannot write the package state, the dpkg database or the
  trusted key, and every payload path is confined to the prefix,
  so deployment folders, NovaBase data and dashboard state are
  out of reach. Maintainer scripts run only for the audited
  allowlist of base packages.
* One lock serializes package work and the engine lowers its own
  priority, so installs cannot starve the supervisor, tunnel,
  dashboard or NovaBase.
* Command proof runs before success is reported. Receipts land
  in `var/lib/agt-pkg/receipts`, the log in `var/log/agt-pkg.log`,
  and the shared queue file backs `pkg queue` cancel and retry.

## Base set

agt-pkg, ca-certificates, python 3.12.10 with pip 25.0.1 wheel, the exact version ensurepip in Python 3.12.10 names
restored into ensurepip so pip and venv work at source, curl
8.14.1, jq 1.7.1 native bionic, dpkg 1.22.22, apt 3.0.4, and the library
packages they need. Python and curl payloads come from the
proven bootstrap tree. jq and dpkg are cross compiled for the
AGT prefix. When real apt and dpkg stand in the prefix, pkg
delegates download to apt against the verified local mirror and
says which engine ran. Before they land, the internal `.deb`
engine runs and says so plainly.

## Known limits of the spec road

FeatureHost grammar is closed. Capabilities are watch link, XFCE
link and exit info only. There is no shell action, no file write
action, no package action and no web dashboard section action.
The files data source roots are downloads, deployment and agent
only, so it cannot read the prefix. The Extension section therefore
cannot honestly show a live package queue or log and cannot install
with one tap. It can show live add on status and the live add on
row from the addons data source, open the terminal, open the
dashboard terminal, pick a catalog package and copy exact commands.
That is the richest honest section the grammar allows without an
APK change.

## Build and test

    python3 tools/packages/build_repo.py keygen --seed PATH
    python3 tools/packages/build_repo.py build \
      --defs packages/defs --repo packages/repo --seed PATH
    python3 tools/packages/build_addon.py packages/packages-addon.zip
    python3 tools/packages/build_feature.py
    python3 tools/packages/build_spec.py --base BASE.json \
      --out NEXT.json --device agt-xxxxxxxx
    python3 packages/tests/test_pkg.py

Run the repo build twice on first setup so the `agt-pkg`
package carries the generated trusted public key. Later builds
are byte reproducible.
