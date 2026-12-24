#!/usr/bin/env python3
"""Isolated prefix tests for AGT pkg. Run: python3 packages/tests/test_pkg.py"""
import fcntl
import json
import os
import shutil
import subprocess
import sys
import tempfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
sys.path.insert(0, os.path.join(ROOT, "tools", "packages"))
import build_repo  # noqa: E402

PASS = []
FAIL = []


def check(name, condition, detail=""):
    if condition:
        PASS.append(name)
        print("PASS " + name)
    else:
        FAIL.append(name)
        print("FAIL " + name + " " + str(detail)[:400])


def write_def(defs, name, version, files, depends="", proof="", expect="",
              scripts=None, conflicts=""):
    payload = os.path.join(defs, "payload", name + "-" + version)
    for relative, text in files.items():
        path = os.path.join(payload, relative)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(text)
        if relative.startswith("bin/"):
            os.chmod(path, 0o755)
    definition = {
        "name": name, "version": version, "arch": "all",
        "depends": depends, "conflicts": conflicts,
        "description": name + " test package",
        "proof": proof, "proofExpect": expect,
        "payloadRoot": payload,
    }
    if scripts:
        definition["scripts"] = scripts
    with open(os.path.join(defs, name + "-" + version + ".json"), "w") as handle:
        json.dump(definition, handle)


def main():
    tmp = tempfile.mkdtemp(prefix="agt-pkg-test-")
    try:
        defs = os.path.join(tmp, "defs")
        repo = os.path.join(tmp, "repo")
        prefix = os.path.join(tmp, "prefix")
        home = os.path.join(tmp, "home")
        os.makedirs(defs)
        os.makedirs(home)
        write_def(defs, "libhello", "1.0", {"lib/libhello.txt": "lib v1\n"})
        write_def(
            defs, "hello", "1.0",
            {"bin/hello": "#!/bin/sh\necho hello 1.0\n", "share/hello/old.txt": "old\n"},
            depends="libhello", proof="hello", expect="hello 1.0",
        )
        write_def(
            defs, "hello", "2.0",
            {"bin/hello": "#!/bin/sh\necho hello 2.0\n"},
            depends="libhello", proof="hello", expect="hello 2.0",
        )
        write_def(defs, "conflicter", "1.0", {"bin/conflicter": "#!/bin/sh\necho x\n"},
                  conflicts="hello")
        write_def(
            defs, "jq", "9.9", {"bin/jq": "#!/bin/sh\necho jq-test\n"},
            scripts={"postinst": "#!/bin/sh\nexit 3\n"},
        )
        write_def(defs, "needmissing", "1.0", {"bin/nm": "#!/bin/sh\necho x\n"},
                  depends="doesnotexist")
        write_def(
            defs, "stdinreader", "1.0",
            {"bin/stdinreader": "#!/bin/sh\ncat >/dev/null\nprintf '\\220\\n'\necho stdinreader 1.0\n"},
            proof="stdinreader", expect="stdinreader 1.0",
        )
        seed = os.urandom(32)
        built, pub = build_repo.build_repo(defs, repo, seed, "stable", strict_dependencies=False)
        check("repo builds seven stanzas", len(built) == 7, built)

        # Reproducibility: rebuild into a second repo, same hashes.
        repo2 = os.path.join(tmp, "repo2")
        build_repo.build_repo(defs, repo2, seed, "stable", strict_dependencies=False)
        same = True
        for base, _dirs, names in os.walk(repo):
            for name in names:
                first = open(os.path.join(base, name), "rb").read()
                second_path = os.path.join(repo2, os.path.relpath(os.path.join(base, name), repo))
                if not os.path.exists(second_path) or open(second_path, "rb").read() != first:
                    same = False
        check("repo build reproducible", same)

        os.makedirs(os.path.join(prefix, "etc", "agt-pkg"), exist_ok=True)
        with open(os.path.join(prefix, "etc", "agt-pkg", "trusted.pub"), "w") as handle:
            handle.write(pub + "\n")
        env = dict(os.environ)
        env["AGT_HOME"] = home
        env["AGT_PKG_UNIVERSAL_OFFLINE"] = "1"
        # Simulate the arm64 phone CPU. The build host is
        # x86_64, and pkg now asks for its own CPU index
        # path, so without this the test would look for
        # binary-amd64 in an arm64 test repo.
        env["AGT_PKG_ARCH"] = "arm64"

        def pkg(*args, repo_url=None):
            command = [
                sys.executable, os.path.join(ROOT, "packages", "pkg"),
                "--prefix", prefix, "--repo", repo_url or ("file://" + repo),
                "--yes",
            ] + list(args)
            return subprocess.run(
                command, capture_output=True, text=True, env=env, timeout=120
            )

        result = pkg("search", "hello")
        check("search before update still answers every road",
              result.returncode == 0 and "Roads for hello" in result.stdout
              and "native index is empty" in result.stdout, result.stdout + result.stderr)

        result = pkg("update")
        check("update verifies signature", result.returncode == 0
              and "signature verified" in result.stdout, result.stdout + result.stderr)

        result = pkg("search", "hello")
        check("search finds hello", result.returncode == 0 and "hello 2.0" in result.stdout, result.stdout)

        result = pkg("install", "hello")
        check("install with dependency and proof", result.returncode == 0
              and "installed libhello" in result.stdout
              and "installed hello 2.0" in result.stdout, result.stdout + result.stderr)
        hello_bin = os.path.join(prefix, "bin", "hello")
        out = subprocess.run([hello_bin], capture_output=True, text=True)
        check("installed command runs", out.stdout.strip() == "hello 2.0", out.stdout)

        result = pkg("install", "stdinreader")
        check("proof command stdin is closed", result.returncode == 0
              and "installed stdinreader 1.0" in result.stdout,
              result.stdout + result.stderr)
        result = pkg("list-installed")
        check("list-installed shows both", "hello 2.0" in result.stdout
              and "libhello 1.0" in result.stdout, result.stdout)

        result = pkg("show", "hello")
        check("show detail", "Installed: 2.0" in result.stdout, result.stdout)

        result = pkg("files", "hello")
        check("files lists owned paths", "/bin/hello" in result.stdout, result.stdout)

        result = pkg("install", "hello")
        check("reinstall of current is a no op", "already installed" in result.stdout, result.stdout)

        result = pkg("reinstall", "hello")
        check("explicit reinstall works", result.returncode == 0
              and "installed hello 2.0" in result.stdout, result.stdout + result.stderr)

        result = pkg("remove", "libhello")
        check("remove of needed dependency refused",
              result.returncode == 1 and "depends on" in result.stderr, result.stderr)

        result = pkg("install", "conflicter")
        check("conflict refused", result.returncode == 1
              and "conflicts with" in result.stderr, result.stderr)

        result = pkg("install", "needmissing")
        check("missing dependency refused", result.returncode == 1
              and "doesnotexist" in result.stderr, result.stderr)

        result = pkg("install", "Bad_Name!")
        check("bad package name refused", result.returncode == 1
              and "bad package name" in result.stderr, result.stderr)

        result = pkg("remove", "python")
        check("protected core removal refused", result.returncode == 1
              and "protected core" in result.stderr, result.stderr)

        # Rollback: signed package with failing postinst, no name allowlist.
        result = pkg("install", "jq")
        check("failing postinst rolls back", result.returncode == 1
              and "Rolled back" in result.stdout
              and not os.path.exists(os.path.join(prefix, "bin", "jq")),
              result.stdout + result.stderr)
        result = pkg("list-installed")
        check("rollback keeps status clean", "jq" not in result.stdout, result.stdout)

        # Lock held.
        lock_path = os.path.join(prefix, "var", "lib", "agt-pkg", "lock")
        handle = open(lock_path, "a+")
        fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        result = pkg("install", "hello")
        check("lock held refused with owner", result.returncode == 1
              and "package lock held" in result.stderr, result.stderr)
        fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
        handle.close()

        # Corrupt download: flip bytes in the pool copy after update.
        pool_file = os.path.join(repo, "pool", "main", "conflicter_1.0_all.deb")
        original = open(pool_file, "rb").read()
        with open(pool_file, "wb") as out_handle:
            out_handle.write(original[:-10] + b"0123456789")
        result = pkg("remove", "hello")
        check("remove hello works", result.returncode == 0
              and not os.path.exists(hello_bin), result.stdout + result.stderr)
        result = pkg("install", "conflicter")
        check("corrupt download checksum refused", result.returncode == 1
              and "checksum" in result.stderr, result.stderr)
        with open(pool_file, "wb") as out_handle:
            out_handle.write(original)

        # Signature failure: tamper Release in a copied repo.
        bad_repo = os.path.join(tmp, "badrepo")
        shutil.copytree(repo, bad_repo)
        release = os.path.join(bad_repo, "dists", "stable", "Release")
        with open(release, "a") as out_handle:
            out_handle.write("Tampered: yes\n")
        result = pkg("update", repo_url="file://" + bad_repo)
        check("signature failure refused", result.returncode == 1
              and "signature verification failed" in result.stderr, result.stderr)

        # Upgrade road: reinstall hello 2.0, then publish only 1.0 repo
        # is a downgrade and must not be chosen by upgrade.
        result = pkg("install", "hello")
        check("install hello again after remove", result.returncode == 0, result.stdout + result.stderr)
        result = pkg("upgrade")
        check("upgrade with nothing newer is clean", result.returncode == 0, result.stdout + result.stderr)

        # Interrupted transaction recovery.
        state = os.path.join(prefix, "var", "lib", "agt-pkg")
        snapshot = os.path.join(state, "snapshots", "interrupted-test")
        os.makedirs(os.path.join(snapshot, "files"), exist_ok=True)
        with open(os.path.join(snapshot, "manifest.json"), "w") as out_handle:
            json.dump({"bin/hello": {"kind": "absent"}}, out_handle)
        with open(os.path.join(state, "journal.json"), "w") as out_handle:
            json.dump({
                "txid": "interrupted-test", "action": "install",
                "packages": ["hello"], "phase": "applying",
                "snapshot": snapshot,
            }, out_handle)
        result = pkg("repair")
        check("repair recovers interrupted transaction",
              result.returncode == 0 and "Recovered interrupted" in result.stdout
              and not os.path.exists(hello_bin), result.stdout + result.stderr)
        # Status still lists hello; repair index verified. Reinstall
        # restores the file through the normal road.
        result = pkg("reinstall", "hello")
        check("reinstall after recovery restores command",
              result.returncode == 0 and os.path.exists(hello_bin),
              result.stdout + result.stderr)

        # Channel save proof.
        result = pkg("channel", "testing")
        check("channel set saves and reads back", result.returncode == 0
              and "read back: testing" in result.stdout, result.stdout)
        result = pkg("channel", "stable")
        check("channel back to stable", "read back: stable" in result.stdout, result.stdout)
        result = pkg("channel", "nightly")
        check("bad channel refused", result.returncode == 1, result.stderr)

        # Queue cancel and retry on the shared queue file.
        queue = [{"id": "q1", "action": "install", "packages": ["hello"],
                  "status": "failed"}]
        with open(os.path.join(state, "queue.json"), "w") as out_handle:
            json.dump(queue, out_handle)
        result = pkg("queue", "retry", "q1")
        check("queue retry", result.returncode == 0 and "now queued" in result.stdout, result.stdout)
        result = pkg("queue", "cancel", "q1")
        check("queue cancel", result.returncode == 0 and "now cancelled" in result.stdout, result.stdout)
        result = pkg("queue")
        check("queue list", "q1 install hello [cancelled]" in result.stdout, result.stdout)

        result = pkg("clean")
        check("clean frees cache", result.returncode == 0 and "Cleaned" in result.stdout, result.stdout)
        cache = os.path.join(prefix, "var", "cache", "agt-pkg", "archives")
        check("cache empty after clean",
              not [n for n in os.listdir(cache) if n.endswith(".deb")])

        result = pkg("version")
        check("version reports engine honestly", "agt-pkg 1.1.5" in result.stdout
              and "internal .deb engine" in result.stdout, result.stdout)
        result = pkg("config")
        check("maintainer script policy defaults prompt", "maintainer-scripts prompt" in result.stdout, result.stdout)
        result = pkg("config", "maintainer-scripts", "deny")
        check("maintainer script policy saves", "maintainer-scripts deny" in result.stdout, result.stdout)
        result = pkg("install", "jq")
        check("maintainer script deny policy clear", result.returncode == 1 and "owner policy is deny" in result.stderr, result.stderr)
        result = pkg("config", "maintainer-scripts", "prompt")
        check("maintainer script policy prompt restores", "maintainer-scripts prompt" in result.stdout, result.stdout)
        result = pkg("source-add", "example", "https://example.invalid/debian", "trixie", "main")
        check("user apt source saves with compatibility truth", result.returncode == 0 and "bionic" in result.stdout and "agt-distro login debian" in result.stdout, result.stdout + result.stderr)
        result = pkg("source-list")
        check("user apt source lists", "agt-user-source:example" in result.stdout, result.stdout)
        result = pkg("source-remove", "example")
        check("user apt source removes", result.returncode == 0 and "removed" in result.stdout, result.stdout)
        result = pkg("install", "helloo")
        check("missing package guidance plain and exact", result.returncode == 1
              and "helloo is not in the AGT native catalog yet" in result.stderr
              and "Closest matches: hello" in result.stderr
              and "pip install helloo" in result.stderr
              and "agt-distro login alpine" in result.stderr
              and "apk add helloo" in result.stderr
              and "apt-distro login alpine" in result.stderr
              and "pkg request helloo" in result.stderr, result.stderr)
        result = pkg("search", "helloo")
        check("search missing guidance", result.returncode == 0
              and "Closest matches: hello" in result.stdout
              and "pkg request helloo" in result.stdout, result.stdout)
        result = pkg("request", "helloo")
        request_path = os.path.join(prefix, "var", "lib", "agt-pkg", "package-requests.jsonl")
        check("package request saved", result.returncode == 0
              and "Native recipe requested: helloo" in result.stdout
              and os.path.exists(request_path)
              and '"name": "helloo"' in open(request_path).read(), result.stdout + result.stderr)
        result = pkg("install", "openssh")
        check("unavailable package plain line", result.returncode == 1
              and "openssh is unavailable in this AGT build" in result.stderr
              and "apk add openssh" not in result.stderr
              and "apt-get install -y openssh" not in result.stderr
              and "pkg request openssh" not in result.stderr, result.stderr)
        result = pkg("help")
        check("help lists commands", "pkg install" in result.stdout
              and "pkg repair" in result.stdout, result.stdout[:200])

        # Universal roads: parsers, scoring, shim, receipt, doctor.
        import gzip as gzip_mod
        import importlib.machinery
        import importlib.util
        loader = importlib.machinery.SourceFileLoader(
            "agt_pkg_engine", os.path.join(ROOT, "packages", "pkg"))
        spec = importlib.util.spec_from_loader("agt_pkg_engine", loader)
        engine = importlib.util.module_from_spec(spec)
        loader.exec_module(engine)
        apk = engine.parse_apkindex(
            "P:figlet\nV:2.2.5-r3\nT:Banner maker\nD:so:libc\n\n"
            "P:badpkg\nV:1.0\nT:Pulls excluded\nD:openssh-client\n\n",
            "community")
        check("apkindex parse", apk["figlet"]["version"] == "2.2.5-r3"
              and apk["badpkg"]["blockedDep"] is True, apk)
        deb_gz = gzip_mod.compress(
            b"Package: figlet\nVersion: 2.2.5-3\nDescription: Banner\n\n"
            b"Package: other\nVersion: 1\nDescription: Other\n\n")
        deb = engine.parse_packages_gz(deb_gz, "universe")
        check("packages gz parse", deb["figlet"]["version"] == "2.2.5-3"
              and deb["other"]["repo"] == "universe", deb)
        def road_search(roads, native=None):
            return {"name": "x", "native": native, "roads": roads, "notes": []}
        check("road scoring alpine first", engine.choose_road(road_search(
            {"alpine": {"version": "1"}, "pypi": {"version": "2"},
             "npm": {"version": "3", "bins": ["x"]}})) == "alpine")
        check("road scoring npm command beats weak pypi", engine.choose_road(road_search(
            {"pypi": {"version": "0.0.7"},
             "npm": {"version": "3", "bins": ["x"]}})) == "npm")
        check("road scoring pypi beats npm library", engine.choose_road(road_search(
            {"pypi": {"version": "15.0"},
             "npm": {"version": "0.0.0", "bins": []}})) == "pypi")
        check("road scoring native wins", engine.choose_road(road_search(
            {"alpine": {"version": "1"}}, native={"version": "1"})) == "native")
        check("road scoring nowhere is none", engine.choose_road(road_search(
            {"alpine": None, "pypi": None, "npm": None,
             "ubuntu": None, "debian": None})) is None)
        check("blocked names every road", engine._blocked_name("openssh")
              and engine._blocked_name("openssh-client")
              and engine._blocked_name("dropbear")
              and not engine._blocked_name("figlet"))
        check("queued snapshot exact count",
              len(engine.QUEUED_NATIVE_NAMES) == 192
              and "clang" in engine.QUEUED_NATIVE_NAMES
              and "ansible" in engine.QUEUED_NATIVE_NAMES)
        pm = engine.PackageManager(prefix=prefix)
        pm.home = home
        # The index cache name carries the arch. Seed the
        # arm64 cache the pkg subprocess below reads, since
        # this test simulates the arm64 phone CPU while the
        # build host detects as amd64.
        pm.arch = "arm64"
        # Seed an alpine cache so offline federated search sees figlet.
        engine._write_index_cache(pm, "alpine", {
            "figlet": {"version": "2.2.5-r3", "description": "Banner maker",
                       "repo": "community", "blockedDep": False}})
        os.environ["AGT_PKG_UNIVERSAL_OFFLINE"] = "1"
        try:
            found = engine.federated_search(pm, "figlet")
        finally:
            os.environ.pop("AGT_PKG_UNIVERSAL_OFFLINE", None)
        check("federated search offline cache",
              found["roads"]["alpine"]["version"] == "2.2.5-r3"
              and engine.choose_road(found) == "alpine", found)
        result = pkg("search", "figlet")
        check("search shows universal roads", result.returncode == 0
              and "alpine: 2.2.5-r3" in result.stdout
              and "pkg install figlet" in result.stdout, result.stdout)
        result = pkg("search", "openssh")
        check("search openssh plain unavailable", result.returncode == 0
              and "openssh is unavailable in this AGT build" in result.stdout
              and "alpine:" not in result.stdout, result.stdout)
        # Shim never replaces a native binary, clash gets a suffix.
        os.makedirs(os.path.join(prefix, "bin"), exist_ok=True)
        native_bin = os.path.join(prefix, "bin", "figlet")
        with open(native_bin, "w") as handle:
            handle.write("#!/bin/sh\necho native figlet\n")
        shim_path, used, note = engine.make_shim(
            pm, "figlet", ["/bin/echo", "distro figlet"], "figlet")
        check("shim conflict suffixed, native kept",
              used == "figlet.figlet" and "already stands" in note
              and "native figlet" in open(native_bin).read(), (used, note))
        out = subprocess.run([shim_path, "hello"], capture_output=True, text=True)
        check("shim passes args", "distro figlet hello" in out.stdout, out.stdout)
        # Receipt list, doctor and remove logic with a fake distro rootfs.
        rootfs = engine.distro_rootfs(pm, "alpine")
        os.makedirs(os.path.join(rootfs, "lib/apk/db"), exist_ok=True)
        with open(os.path.join(rootfs, "lib/apk/db/installed"), "w") as handle:
            handle.write("P:figlet\nV:2.2.5-r3\n\n")
        receipt = {
            "name": "figlet", "road": "alpine", "distro": "alpine",
            "package": "figlet", "version": "2.2.5-r3",
            "binaries": ["/usr/bin/figlet"],
            "shims": [{"command": used, "shim": shim_path,
                       "target": "/usr/bin/figlet"}],
            "installedAt": 1, "updatedAt": 1,
        }
        engine.save_universal_receipt(pm, receipt)
        result = pkg("list-installed")
        check("list shows universal road tag",
              "figlet 2.2.5-r3 [alpine]" in result.stdout, result.stdout)
        result = pkg("doctor")
        check("doctor verifies universal receipt", result.returncode == 0
              and "ok: figlet 2.2.5-r3 (alpine road)" in result.stdout,
              result.stdout + result.stderr)
        result = pkg("files", "figlet")
        check("files shows universal shim", shim_path in result.stdout, result.stdout)
        # Remove with the distro tool stubbed by a fake agt-distro.
        fake_tool = os.path.join(prefix, "bin", "agt-distro")
        with open(fake_tool, "w") as handle:
            handle.write("#!/bin/sh\necho fake distro $@\nexit 0\n")
        os.chmod(fake_tool, 0o755)
        result = pkg("remove", "figlet")
        check("universal remove clears shim and receipt",
              result.returncode == 0 and not os.path.exists(shim_path)
              and engine.find_universal_receipt(pm, "figlet") is None
              and os.path.exists(native_bin), result.stdout + result.stderr)
        os.remove(native_bin)
        os.remove(fake_tool)
        # npm style env node shebang shim names the prefix node,
        # since Android has no /usr/bin/env to exec through.
        local_bin = os.path.join(home, ".local", "bin")
        os.makedirs(local_bin, exist_ok=True)
        with open(os.path.join(local_bin, "cowsay"), "w") as handle:
            handle.write("#!/usr/bin/env node\nconsole.log(1)\n")
        node_shims, _notes = engine._shims_for_local_scripts(
            pm, ["cowsay"], "cowsay")
        shim_body = open(node_shims[0]["shim"]).read()
        check("npm shim names prefix node interpreter",
              os.path.join(prefix, "bin", "node") in shim_body, shim_body)
        engine.remove_shim(node_shims[0]["shim"])
        os.remove(os.path.join(local_bin, "cowsay"))
        # Debian alternatives name binary joins the shim list.
        ubuntu_root = engine.distro_rootfs(pm, "ubuntu")
        os.makedirs(os.path.join(ubuntu_root, "usr/bin"), exist_ok=True)
        alt_link = os.path.join(ubuntu_root, "usr/bin/figlet")
        if not os.path.lexists(alt_link):
            os.symlink("figlet-figlet", alt_link)
        with_name = engine._with_name_binary(
            pm, "ubuntu", "figlet", ["/usr/bin/figlet-figlet"])
        check("alternatives name binary shimmed",
              "/usr/bin/figlet" in with_name, with_name)

        receipts = os.listdir(os.path.join(state, "receipts"))
        check("receipts written", len(receipts) >= 4, receipts)
        log_text = open(os.path.join(prefix, "var", "log", "agt-pkg.log")).read()
        check("log written", "update channel=stable" in log_text, log_text[:200])
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    print("TOTAL pass=%d fail=%d" % (len(PASS), len(FAIL)))
    if FAIL:
        print("FAILED: " + ", ".join(FAIL))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
