#!/usr/bin/env python3
import importlib.machinery
import importlib.util
import io
import os
import shutil
import subprocess
import tarfile
import tempfile
import unittest

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))


def load(name, path):
    loader = importlib.machinery.SourceFileLoader(name, path)
    spec = importlib.util.spec_from_loader(name, loader)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class DistroShellTests(unittest.TestCase):
    def test_distro_catalog_three(self):
        distro = load("agt_distro", os.path.join(ROOT, "packages/agt-distro"))
        self.assertEqual(sorted(distro.DISTROS), ["alpine", "debian", "ubuntu"])
        for info in distro.DISTROS.values():
            self.assertTrue(info["url"].startswith("https://"))
            self.assertEqual(len(info["sha256"]), 64)
            self.assertNotIn("openssh", " ".join(info["proof"]).lower())
            self.assertNotIn("ssh", " ".join(info["proof"]).lower().replace("https", ""))

    def test_alias_spelling_normalization(self):
        distro = load("agt_distro_alias", os.path.join(ROOT, "packages/agt-distro"))
        self.assertEqual(distro.normalize_distro_name("alphine"), "alpine")
        self.assertEqual(distro.normalize_distro_name("ubantu"), "ubuntu")
        self.assertEqual(distro.normalize_argv(["login", "alphine"]), ["login", "alpine"])
        self.assertEqual(distro.normalize_argv(["run", "debain", "--", "id"]), ["run", "debian", "--", "id"])
        import json
        defn = json.load(open(os.path.join(ROOT, "packages/defs/agt-distro.json")))
        self.assertEqual(defn["links"]["bin/apt-distro"], "agt-distro")
        self.assertEqual(defn["links"]["bin/proot-distro"], "agt-distro")

    def test_home_anchored_to_owner_home(self):
        distro = load("agt_distro_home", os.path.join(ROOT, "packages/agt-distro"))
        old_home = os.environ.get("HOME")
        old_owner = os.environ.pop("AGT_OWNER_HOME", None)
        old_data = os.environ.pop("AGT_DISTRO_HOME", None)
        os.environ["HOME"] = "/data/user/0/com.novainc.agt/files/agt/agents/phoenix/home"
        try:
            self.assertEqual(
                distro.home_dir(),
                "/data/data/com.novainc.agt/files/home",
            )
            self.assertTrue(
                distro.data_root().endswith("/files/home/.local/share/agt-distro")
            )
        finally:
            if old_home is None:
                os.environ.pop("HOME", None)
            else:
                os.environ["HOME"] = old_home
            if old_owner is not None:
                os.environ["AGT_OWNER_HOME"] = old_owner
            if old_data is not None:
                os.environ["AGT_DISTRO_HOME"] = old_data

    def test_checksum_refusal(self):
        distro = load("agt_distro2", os.path.join(ROOT, "packages/agt-distro"))
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "rootfs.tar.gz")
            open(path, "wb").write(b"bad")
            with self.assertRaises(distro.DistroError):
                distro.verify_checksum(path, "0" * 64)

    def test_safe_extract_and_configure(self):
        distro = load("agt_distro3", os.path.join(ROOT, "packages/agt-distro"))
        with tempfile.TemporaryDirectory() as tmp:
            archive = os.path.join(tmp, "rootfs.tar.gz")
            with tarfile.open(archive, "w:gz") as tar:
                for name, data, mode in [
                    ("bin/sh", b"#!/bin/sh\n", 0o755),
                    ("etc/os-release", b"ID=alpine\n", 0o644),
                ]:
                    info = tarfile.TarInfo(name)
                    info.size = len(data)
                    info.mode = mode
                    tar.addfile(info, io.BytesIO(data))
                link = tarfile.TarInfo("bin/ash")
                link.type = tarfile.SYMTYPE
                link.linkname = "sh"
                tar.addfile(link)
            root = os.path.join(tmp, "rootfs")
            skipped = distro.extract_rootfs(archive, root)
            distro.configure("alpine", root)
            self.assertEqual(skipped, [])
            self.assertTrue(os.path.exists(os.path.join(root, "etc/resolv.conf")))
            self.assertIn("v3.25", open(os.path.join(root, "etc/apk/repositories")).read())

    def test_configure_one_apt_source_shape(self):
        distro = load("agt_distro_src", os.path.join(ROOT, "packages/agt-distro"))
        with tempfile.TemporaryDirectory() as tmp:
            for name, dup in (("ubuntu", "ubuntu.sources"), ("debian", "debian.sources")):
                root = os.path.join(tmp, name)
                sources_d = os.path.join(root, "etc/apt/sources.list.d")
                os.makedirs(sources_d)
                open(os.path.join(sources_d, dup), "w").write("Types: deb\n")
                open(os.path.join(sources_d, "user-added.list"), "w").write("deb https://example.invalid stable main\n")
                distro.configure(name, root)
                self.assertFalse(os.path.exists(os.path.join(sources_d, dup)))
                self.assertTrue(os.path.exists(os.path.join(sources_d, "user-added.list")))
                self.assertIn("deb http", open(os.path.join(root, "etc/apt/sources.list")).read())

    def test_xz_extract_external_decompressor(self):
        if not (shutil.which("xz") or shutil.which("unxz") or shutil.which("busybox")):
            self.skipTest("no xz decompressor on host")
        distro = load("agt_distro_xz", os.path.join(ROOT, "packages/agt-distro"))
        with tempfile.TemporaryDirectory() as tmp:
            plain = os.path.join(tmp, "rootfs.tar")
            with tarfile.open(plain, "w") as tar:
                info = tarfile.TarInfo("bin/sh")
                data = b"#!/bin/sh\n"
                info.size = len(data)
                info.mode = 0o755
                tar.addfile(info, io.BytesIO(data))
            archive = plain + ".xz"
            if shutil.which("xz"):
                subprocess.run(["xz", "-k", "-f", plain], check=True)
            else:
                self.skipTest("xz compressor missing on host")
            root = os.path.join(tmp, "rootfs")
            skipped = distro.extract_rootfs(archive, root)
            self.assertEqual(skipped, [])
            self.assertTrue(os.path.exists(os.path.join(root, "bin/sh")))

    def test_unsafe_path_refused(self):
        distro = load("agt_distro4", os.path.join(ROOT, "packages/agt-distro"))
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(distro.DistroError):
                distro.safe_member_path(tmp, "../escape")

    def test_proot_seccomp_stays_enabled(self):
        text = open(os.path.join(ROOT, "packages/agt-distro"), encoding="utf-8").read()
        self.assertNotIn('"PROOT_NO_SECCOMP":', text)
        self.assertIn("external commands such as id and", text)

    def test_shell_profile_features(self):
        text = open(os.path.join(ROOT, "packages/shell/agt-profile.sh"), encoding="utf-8").read()
        for needle in [
            "HISTFILE", "histappend", "checkwinsize", "alias ll", "grep --color=auto",
            "MANPATH", "EDITOR", "C.UTF-8", "command_not_found_handle", "alias apt-distro", "alias proot-distro",
            "_agt_pkg_complete", "_agt_distro_complete", "complete -F _agt_simple_complete apt apt-get dpkg pip pip3 git",
            "[agt:$(agt_context)]",
        ]:
            self.assertIn(needle, text)

    def test_shell_setup_idempotent(self):
        setup = load("agt_shell_setup", os.path.join(ROOT, "packages/shell/agt-shell-setup"))
        with tempfile.TemporaryDirectory() as tmp:
            old_home = setup.HOME
            setup.HOME = tmp
            try:
                self.assertEqual(setup.main(), 0)
                first = open(os.path.join(tmp, ".bashrc"), encoding="utf-8").read()
                self.assertEqual(setup.main(), 0)
                second = open(os.path.join(tmp, ".bashrc"), encoding="utf-8").read()
                self.assertEqual(first, second)
                self.assertEqual(second.count(setup.MARKER), 1)
                self.assertTrue(os.path.exists(os.path.join(tmp, ".agt-profile.sh")))
            finally:
                setup.HOME = old_home


    def test_exec_command_text(self):
        distro = load("agt_distro_exec", os.path.join(ROOT, "packages/agt-distro"))
        self.assertEqual(
            distro.normalize_argv(["exec", "alphine", "--", "figlet", "hi"]),
            ["exec", "alpine", "--", "figlet", "hi"],
        )
        text = distro.exec_command_text(
            ["/usr/bin/figlet", "a b", "it's"],
            cwd="/data/data/com.novainc.agt/files/home/work dir",
            owner_home="/data/data/com.novainc.agt/files/home",
        )
        self.assertTrue(text.startswith("cd '/home/agt/work dir' && exec /usr/bin/figlet 'a b' "), text)
        outside = distro.exec_command_text(
            ["/usr/bin/id"], cwd="/system",
            owner_home="/data/data/com.novainc.agt/files/home",
        )
        self.assertEqual(outside, "exec /usr/bin/id")

if __name__ == "__main__":
    unittest.main(verbosity=2)
