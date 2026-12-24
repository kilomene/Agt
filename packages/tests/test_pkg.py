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
        check("search before update refuses empty index",
              result.returncode == 1 and "run pkg update" in result.stderr, result.stderr)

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
        check("version reports engine honestly", "agt-pkg 1.0.10" in result.stdout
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
