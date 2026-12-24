#!/usr/bin/env python3
"""Internal core Packages layout checks. Run: python3 this file."""
import json
import os
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
PASS = []
FAIL = []


def check(name, ok, detail=""):
    (PASS if ok else FAIL).append(name)
    print(("PASS " if ok else "FAIL ") + name + ((" " + detail) if detail and not ok else ""))


def read(rel):
    return open(os.path.join(ROOT, rel), encoding="utf-8").read()


for name, engine in [
    ("pkg", "agt-pkg/engine.py"),
    ("agt-distro", "agt-distro/engine.py"),
    ("agt-shell-setup", "agt-shell/setup.py"),
]:
    wrapper = read("packages/bin/" + name)
    check(name + " wrapper execs prefix libexec", "libexec" in wrapper and engine in wrapper)
    check(name + " wrapper has no addons path", "addons" not in wrapper)

for defn, dest in [
    ("agt-pkg.json", "libexec/agt-pkg/engine.py"),
    ("agt-distro.json", "libexec/agt-distro/engine.py"),
    ("agt-shell.json", "libexec/agt-shell/setup.py"),
]:
    data = json.load(open(os.path.join(ROOT, "packages/defs", defn)))
    check(defn + " installs libexec engine", dest in data.get("filesFrom", {}))

for rel in ["packages/shell/agt-profile.sh", "packages/shell/etc-profile.sh"]:
    text = read(rel)
    check(rel + " PATH prefix first", "addons/bin:" not in text and "bin:$HOME/.local/bin" in text)

feature = json.load(open(os.path.join(ROOT, "packages/spec/packages-feature.json")))
check("feature requires no addon", feature.get("requires") == {})
blob = json.dumps(feature)
check("feature has core status", "Internal core, always present" in blob)
check("feature has no addon status binding", '"source": "addon"' not in blob and '"source": "addons"' not in blob)

native = read("app/src/main/java/com/novainc/agt/linux/NativeLinux.kt")
path_block = native[native.index('"PATH" to'):native.index('"TMPDIR"')]
check("native PATH prefix before addons",
      path_block.index("binDir.absolutePath") < path_block.index("addonsBinDir.absolutePath"))
check("bootstrap merge preserves prefix", "mergeBootstrapIntoPrefix" in native)
check("pty resize wired", "setWindowSize" in read("app/src/main/java/com/novainc/agt/linux/NativePty.kt")
      and "fun resize" in read("app/src/main/java/com/novainc/agt/linux/ShellSession.kt"))
check("bootstrap merge preserves dpkg owned paths",
      "dpkgOwnedPaths" in native and "rel in owned" in native)

# Intake wake: a verified job insert rings JobEngine.requestPoll
# through the seam AgtRuntime wires, so a dark phone claims the
# row at once instead of at the next two minute poll. The
# Firebase doorbell road rings the same requestPoll unchanged.
intake = read("app/src/main/java/com/novainc/agt/intake/IntakeServer.kt")
runtime = read("app/src/main/java/com/novainc/agt/core/AgtRuntime.kt")
check("intake verified insert wakes job engine",
      "onVerifiedJobInserted = { jobEngine.requestPoll() }" in runtime
      and intake.index("desk.submitJob") < intake.index("onVerifiedJobInserted()"))
check("firebase doorbell still rings requestPoll",
      "pollJobsOnce" in runtime and runtime.count("jobEngine.requestPoll()") >= 2)

# Terminal resize on both surfaces: the app console measures
# its box and reapplies the size on tab switch, the web page
# posts to the resize endpoint and keeps data-running in sync
# so a shell connected after page load still receives its
# size, and the server forwards into the session seam.
console = read("app/src/main/java/com/novainc/agt/ui/ConsoleScreen.kt")
pages = read("app/src/main/java/com/novainc/agt/dashboard/DashboardPages.kt")
server = read("app/src/main/java/com/novainc/agt/dashboard/DashboardServer.kt")
check("app console resize wired with tab reapply",
      "onSizeChanged" in console
      and "sessionFor(activeTab)?.resize(rows, cols)" in console
      and "LaunchedEffect(activeTab)" in console)
check("web terminal resize wired and data-running synced",
      "/api/terminal/resize" in pages
      and "setAttribute('data-running',running?'1':'0')" in pages
      and '"/api/terminal/resize"' in server
      and "terminal.resize(session.tokenHash, rows, cols)" in server)

print("core migration tests pass %d fail %d" % (len(PASS), len(FAIL)))
sys.exit(1 if FAIL else 0)
