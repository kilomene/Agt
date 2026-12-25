#!/usr/bin/env python3
import importlib.machinery
import importlib.util
import io
import os
import shutil
import pty
import re
import select
import signal
import subprocess
import time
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
        spellings = {
            "aphin": "alpine", "aphine": "alpine",
            "alphine": "alpine", "alpin": "alpine",
            "alpine": "alpine", "ubantu": "ubuntu",
            "ubunto": "ubuntu", "ubuntu": "ubuntu",
            "debain": "debian", "debian13": "debian",
            "debian": "debian",
        }
        for spelling, canonical in spellings.items():
            self.assertEqual(distro.normalize_distro_name(spelling), canonical)
            for command in ("login", "doctor", "install", "remove"):
                self.assertEqual(
                    distro.normalize_argv([command, spelling]),
                    [command, canonical])
        self.assertEqual(distro.normalize_argv(["run", "debain", "--", "id"]), ["run", "debian", "--", "id"])
        calls = []
        real_doctor = distro.doctor
        distro.run_distro = lambda name: calls.append(("login", name)) or 0
        distro.doctor = lambda name=None: calls.append(("doctor", name)) or 0
        distro.install = lambda name, force=False: calls.append(("install", name)) or 0
        distro.remove = lambda name, assume_yes=False: calls.append(("remove", name)) or 0
        for spelling, canonical in spellings.items():
            for command in ("login", "doctor", "install", "remove"):
                self.assertEqual(distro.main([command, spelling]), 0)
                self.assertEqual(calls[-1], (command, canonical))
        err = io.StringIO()
        with __import__("contextlib").redirect_stderr(err):
            code = distro.main(["login", "alpnie"])
        self.assertEqual(code, 2)
        self.assertIn("Closest match: alpine", err.getvalue())
        self.assertIn("Try: agt-distro login alpine", err.getvalue())
        self.assertNotIn("usage:", err.getvalue())
        self.assertNotIn("invalid choice", err.getvalue())
        distro.doctor = real_doctor
        with tempfile.TemporaryDirectory() as tmp:
            old_env = os.environ.get("AGT_DISTRO_HOME")
            os.environ["AGT_DISTRO_HOME"] = tmp
            distro.detect_arch = lambda: "armhf"
            out = io.StringIO()
            try:
                with __import__("contextlib").redirect_stdout(out):
                    self.assertEqual(distro.main(["doctor", "aphine"]), 0)
            finally:
                if old_env is None:
                    os.environ.pop("AGT_DISTRO_HOME", None)
                else:
                    os.environ["AGT_DISTRO_HOME"] = old_env
            self.assertIn("alpine\t3.25.1\tnot installed", out.getvalue())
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
        # Minimal safe profile after Infinix signal 31.
        # Static prompt, aliases and guidance only. Heavy
        # startup hooks are banned by regression test.
        text = open(os.path.join(ROOT, "packages/shell/agt-profile.sh"), encoding="utf-8").read()
        for needle in [
            "alias ll", "command_not_found_handle",
            "alias apt-distro", "alias proot-distro",
            "[agt:native]",
        ]:
            self.assertIn(needle, text)
        for banned in [
            "HISTFILE", "histappend", "PROMPT_COMMAND",
            "command -v nano", "complete -F",
            "[agt:$(agt_context)]",
        ]:
            self.assertNotIn(banned, text)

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

    def test_login_auto_installs_and_guest_accessfix_rides(self):
        # Fresh fleet phone shape: no rootfs installed yet,
        # armhf arch, accessfix library in prefix lib, loader
        # in prefix lib. Login must install once, then hand
        # proot a guest env whose LD_PRELOAD names the fix
        # inside the rootfs, never a host path.
        distro = load("agt_distro_auto", os.path.join(ROOT, "packages/agt-distro"))
        with tempfile.TemporaryDirectory() as tmp:
            prefix = os.path.join(tmp, "usr")
            os.makedirs(os.path.join(prefix, "lib"))
            open(os.path.join(prefix, "lib", "libagtaccessfix.so"), "wb").write(b"fix")
            loader = os.path.join(prefix, "lib", "proot-loader32")
            open(loader, "wb").write(b"\x7fELF loader")
            os.chmod(loader, 0o755)
            old_prefix = distro.PREFIX
            old_env = {k: os.environ.get(k) for k in
                       ("AGT_DISTRO_HOME", "AGT_DISTRO_ARCH", "AGT_OWNER_HOME")}
            distro.PREFIX = prefix
            os.environ["AGT_DISTRO_HOME"] = os.path.join(tmp, "distros")
            os.environ["AGT_DISTRO_ARCH"] = "armhf"
            os.environ["AGT_OWNER_HOME"] = os.path.join(tmp, "home")
            installs = []
            def fake_install(name, force=False):
                installs.append(name)
                root = distro.rootfs_dir(name)
                os.makedirs(os.path.join(root, "bin"), exist_ok=True)
                open(os.path.join(root, "bin", "sh"), "w").write("sh")
                distro.write_text(distro.meta_path(name), "{}\n")
                return 0
            old_install, old_find = distro.install, distro.find_proot
            distro.install = fake_install
            distro.find_proot = lambda: "/native/libproot.so"
            try:
                for name, shell in (("alpine", "/bin/sh"),
                                    ("ubuntu", "/bin/bash"),
                                    ("debian", "/bin/bash")):
                    argv, env = distro.proot_command(name, "cat /etc/os-release")
                    self.assertEqual(argv[0], "/native/libproot.so")
                    self.assertIn(shell, argv)
                    self.assertEqual(env["LD_PRELOAD"],
                                     "/usr/lib/agt/libagtaccessfix.so")
                    self.assertEqual(env["PROOT_LOADER"], loader)
                    self.assertEqual(env["PROOT_LOADER_32"], loader)
                    self.assertNotIn("PROOT_NO_SECCOMP", env)
                    guest_fix = os.path.join(
                        distro.rootfs_dir(name),
                        "usr/lib/agt/libagtaccessfix.so")
                    self.assertTrue(os.path.isfile(guest_fix))
                self.assertEqual(installs, ["alpine", "ubuntu", "debian"])
                # Second login finds it installed, no reinstall.
                distro.proot_command("alpine")
                self.assertEqual(installs, ["alpine", "ubuntu", "debian"])
            finally:
                distro.install, distro.find_proot = old_install, old_find
                distro.PREFIX = old_prefix
                for key, value in old_env.items():
                    if value is None:
                        os.environ.pop(key, None)
                    else:
                        os.environ[key] = value

    def test_find_proot_skips_script_shim_for_native_elf(self):
        # The armhf lite shim in prefix bin is a shell script.
        # Exec of it on Android dies on its interpreter line,
        # so find_proot must prefer the APK native ELF and
        # refuse a script alone in plain words.
        distro = load("agt_distro_find", os.path.join(ROOT, "packages/agt-distro"))
        with tempfile.TemporaryDirectory() as tmp:
            prefix = os.path.join(tmp, "usr")
            os.makedirs(os.path.join(prefix, "bin"))
            shim = os.path.join(prefix, "bin", "proot")
            open(shim, "w").write("#!/bin/sh\nexec libproot.so \"$@\"\n")
            os.chmod(shim, 0o755)
            native = os.path.join(tmp, "lib")
            os.makedirs(native)
            real = os.path.join(native, "libproot.so")
            open(real, "wb").write(b"\x7fELF proot")
            os.chmod(real, 0o755)
            old_prefix = distro.PREFIX
            old_native = os.environ.get("AGT_NATIVE_LIB_DIR")
            old_proot = os.environ.pop("AGT_PROOT", None)
            distro.PREFIX = prefix
            try:
                os.environ["AGT_NATIVE_LIB_DIR"] = native
                self.assertEqual(distro.find_proot(), real)
                os.environ["AGT_NATIVE_LIB_DIR"] = os.path.join(tmp, "empty")
                with self.assertRaises(distro.DistroError):
                    distro.find_proot()
            finally:
                distro.PREFIX = old_prefix
                if old_native is None:
                    os.environ.pop("AGT_NATIVE_LIB_DIR", None)
                else:
                    os.environ["AGT_NATIVE_LIB_DIR"] = old_native
                if old_proot is not None:
                    os.environ["AGT_PROOT"] = old_proot

    def test_run_distro_writes_plain_last_log(self):
        distro = load("agt_distro_log", os.path.join(ROOT, "packages/agt-distro"))
        with tempfile.TemporaryDirectory() as tmp:
            old_env = {k: os.environ.get(k) for k in
                       ("AGT_DISTRO_HOME", "AGT_DISTRO_ARCH", "AGT_OWNER_HOME")}
            os.environ["AGT_DISTRO_HOME"] = os.path.join(tmp, "distros")
            os.environ["AGT_DISTRO_ARCH"] = "armhf"
            os.environ["AGT_OWNER_HOME"] = os.path.join(tmp, "home")
            old_cmd = distro.proot_command
            try:
                distro.proot_command = lambda name, command=None: (
                    ["/bin/false"], {"PROOT_LOADER": "/lib/loader32"})
                self.assertEqual(distro.run_distro("alpine", "id"), 1)
                log = open(os.path.join(
                    tmp, "distros", "logs", "alpine-last.log")).read()
                self.assertIn("exit 1", log)
                self.assertIn("plain words", log)
                self.assertIn("agt-distro doctor", log)
                import sys as _sys
                distro.proot_command = lambda name, command=None: (
                    [_sys.executable, "-c",
                     "import os,signal; os.kill(os.getpid(), signal.SIGSYS)"],
                    {})
                self.assertEqual(distro.run_distro("alpine", "ls"), 128 + 31)
                log = open(os.path.join(
                    tmp, "distros", "logs", "alpine-last.log")).read()
                self.assertIn("signal 31", log)
            finally:
                distro.proot_command = old_cmd
                for key, value in old_env.items():
                    if value is None:
                        os.environ.pop(key, None)
                    else:
                        os.environ[key] = value

    def test_apk_asset_engine_matches_package_engine(self):
        # The APK overlay asset and the package engine are one
        # file in two homes. Drift would ship a stale engine
        # to fleet phones, so bytes must match exactly.
        package = open(os.path.join(ROOT, "packages/agt-distro"), "rb").read()
        asset = open(os.path.join(
            ROOT, "app/src/main/assets/agt-distro-engine.py"), "rb").read()
        self.assertEqual(package, asset)
        self.assertIn(b'VERSION = "1.0.10"', package)

    def test_armhf_proot_shim_interpreter_is_prefix_sh(self):
        builder = load(
            "build_armhf_index_shim",
            os.path.join(ROOT, "tools/packages/build_armhf_index.py"))
        self.assertTrue(builder.proot_shim_text().startswith(
            "#!/data/data/com.novainc.agt/files/usr/bin/sh\n"))
        self.assertTrue(builder.proot_postinst_text().startswith(
            "#!/data/data/com.novainc.agt/files/usr/bin/sh\n"))


    def test_shell_profile_assets_match_and_suggest_closest(self):
        for package_rel, asset_rel in (
            ("packages/shell/etc-profile.sh",
             "app/src/main/assets/agt-etc-profile.sh"),
            ("packages/shell/agt-profile.sh",
             "app/src/main/assets/agt-profile.sh"),
        ):
            self.assertEqual(
                open(os.path.join(ROOT, package_rel), "rb").read(),
                open(os.path.join(ROOT, asset_rel), "rb").read(),
                asset_rel)
        etc = open(os.path.join(
            ROOT, "packages/shell/etc-profile.sh")).read()
        profile = open(os.path.join(
            ROOT, "packages/shell/agt-profile.sh")).read()
        # Regression pin after Infinix signal 31: startup
        # files stay minimal. No prompt command, prompt
        # substitution, editor lookup, completion, history
        # hooks or home bashrc chain may return.
        for banned in ("PROMPT_COMMAND", "$(agt_context)",
                       "command -v nano", "complete -F",
                       "history -a", ".bashrc"):
            self.assertNotIn(banned, etc + profile, banned)
        with tempfile.TemporaryDirectory() as tmp:
            env = dict(os.environ, HOME=tmp,
                       AGT_PREFIX=os.path.join(tmp, "usr"))
            script = (
                "shopt -s expand_aliases; . "
                + os.path.join(ROOT, "packages/shell/agt-profile.sh")
                + "; type apt-distro; type proot-distro; "
                + "agt-ditro login alpine; echo code=$?")
            result = subprocess.run(
                ["bash", "-c", script], env=env,
                capture_output=True, text=True, timeout=30)
            out = result.stdout + result.stderr
            self.assertIn("apt-distro is aliased", out)
            self.assertIn("proot-distro is aliased", out)
            self.assertIn("Did you mean: agt-distro login alpine", out)
            self.assertIn("code=127", out)

    def test_pack_builders_carry_distro_alias_links(self):
        for rel in ("tools/packages/build_armv7_pack.py",
                    "tools/packages/build_bootstrap.py"):
            text = open(os.path.join(ROOT, rel)).read()
            for alias in ("apt-distro", "proot-distro",
                          "aptdistro", "agtdistro"):
                self.assertIn(alias, text, rel + " " + alias)
        armv7 = open(os.path.join(
            ROOT, "tools/packages/build_armv7_pack.py")).read()
        bootstrap = open(os.path.join(
            ROOT, "tools/packages/build_bootstrap.py")).read()
        self.assertIn(
            'pack.add_link("bin/" + alias, "agt-distro")', armv7)
        self.assertIn(
            'links["bin/" + alias] = "agt-distro"', bootstrap)
        native = open(os.path.join(
            ROOT,
            "app/src/main/java/com/novainc/agt/linux/NativeLinux.kt")).read()
        self.assertNotIn('"--rcfile"', native)
        self.assertIn('listOf(bashPath, "-l")', native)
        self.assertIn("AGT_INTERACTIVE_OK", native)
        self.assertIn("AGT_INTERACTIVE_EXTERNAL_OK", native)
        self.assertIn("ensureDistroCommandLinks", native)
        self.assertIn("command -v", native)

    def test_interactive_login_pty_distro_links(self):
        # Owner path proof shape: real PTY, argv derived
        # from Kotlin spawn seam, prompt answers, external
        # ls runs, distro names resolve as real prefix bin
        # links, shell stays alive, clean exit. Android
        # seccomp cannot run here, so argv pin plus PTY
        # road together form regression gate.
        native = open(os.path.join(
            ROOT,
            "app/src/main/java/com/novainc/agt/linux/NativeLinux.kt")
        ).read()
        self.assertNotIn('"--rcfile"', native)
        self.assertIn("argv = shellArgv(bashPath)", native)
        match = re.search(
            r"fun shellArgv\(bashPath: String\): List<String> =\s*"
            r"listOf\(([^)]*)\)", native)
        self.assertIsNotNone(match, "shellArgv seam missing")
        host_bash = shutil.which("bash") or "/bin/bash"
        tokens = [t.strip() for t in match.group(1).split(",")]
        argv = [host_bash if t == "bashPath" else t.strip('"')
                for t in tokens]
        self.assertEqual(argv, [host_bash, "-l"])
        with tempfile.TemporaryDirectory() as tmp:
            home = os.path.join(tmp, "home")
            prefix = os.path.join(tmp, "usr")
            bindir = os.path.join(prefix, "bin")
            os.makedirs(home)
            os.makedirs(bindir)
            wrapper = os.path.join(bindir, "agt-distro")
            with open(wrapper, "w") as handle:
                handle.write("#!/bin/sh\necho agt-distro-test \"$@\"\n")
            os.chmod(wrapper, 0o755)
            aliases = ("apt-distro", "proot-distro",
                       "aptdistro", "agtdistro")
            for alias in aliases:
                os.symlink("agt-distro", os.path.join(bindir, alias))
                self.assertEqual(
                    os.readlink(os.path.join(bindir, alias)),
                    "agt-distro")
            env = {
                "HOME": home,
                "PWD": home,
                "PREFIX": prefix,
                "AGT_PREFIX": prefix,
                "PATH": bindir + ":/usr/bin:/bin",
                "TERM": "xterm-256color",
                "SHELL": host_bash,
                "LANG": "C.UTF-8",
            }
            pid, fd = pty.fork()
            if pid == 0:
                os.chdir(home)
                os.execve(host_bash, argv, env)
            output = b""
            commands = (
                b"echo AGT_PTY_DONE_$((40+2)):$?\n"
                b"ls >/dev/null && echo AGT_PTY_EXTERNAL_$((20+22))\n"
                b"type apt-distro proot-distro aptdistro agtdistro\n"
                b"apt-distro --version\n"
            )
            deadline = time.time() + 15
            sent = False
            status = None
            try:
                while time.time() < deadline:
                    ready, _, _ = select.select([fd], [], [], 0.2)
                    if ready:
                        try:
                            chunk = os.read(fd, 4096)
                        except OSError:
                            chunk = b""
                        if chunk:
                            output += chunk
                            if not sent and (b"$" in output or
                                             b"#" in output):
                                os.write(fd, commands)
                                sent = True
                    if sent and b"agt-distro-test --version" in output:
                        done, status = os.waitpid(pid, os.WNOHANG)
                        self.assertEqual(done, 0,
                                         "shell died mid session")
                        os.write(fd, b"exit\n")
                        _, status = os.waitpid(pid, 0)
                        break
                    done, status = os.waitpid(pid, os.WNOHANG)
                    if done:
                        break
                else:
                    os.kill(pid, signal.SIGKILL)
                    _, status = os.waitpid(pid, 0)
                    self.fail("interactive PTY timed out: " +
                              output.decode(errors="replace"))
                # Drain final output after exit.
                while True:
                    ready, _, _ = select.select([fd], [], [], 0.1)
                    if not ready:
                        break
                    try:
                        chunk = os.read(fd, 4096)
                    except OSError:
                        break
                    if not chunk:
                        break
                    output += chunk
            finally:
                try:
                    os.close(fd)
                except OSError:
                    pass
            text = output.decode(errors="replace")
            self.assertTrue(sent, text)
            self.assertTrue(os.WIFEXITED(status), text)
            self.assertEqual(os.WEXITSTATUS(status), 0, text)
            self.assertIn("AGT_PTY_DONE_42:0", text)
            self.assertIn("AGT_PTY_EXTERNAL_42", text)
            for alias in aliases:
                self.assertIn(
                    alias + " is " + os.path.join(bindir, alias),
                    text)
            self.assertNotIn("aliased", text)
            self.assertIn("agt-distro-test --version", text)

if __name__ == "__main__":
    unittest.main(verbosity=2)
