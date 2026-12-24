#!/usr/bin/env python3
"""Build packages/spec/packages-feature.json from package defs.

The catalog options and snapshot rows come from packages/defs so the
Extension picker can never name a package the signed base index does
not carry. Snapshot wording stays in the generated nodes.
"""
import json
import os
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))


def button(label, icon, action):
    return {"type": "button", "label": label, "icon": icon, "action": action}


def copy_button(label, icon, value):
    return button(label, icon, {"type": "clipboard.copy", "value": value})


def grid(children):
    return {"type": "grid", "columns": 2, "children": children}


def main():
    catalog = []
    defs = os.path.join(ROOT, "packages", "defs")
    for name in sorted(os.listdir(defs)):
        if not name.endswith(".json"):
            continue
        with open(os.path.join(defs, name), encoding="utf-8") as handle:
            item = json.load(handle)
        catalog.append((item["name"], item["version"]))
    catalog.sort(key=lambda item: item[0])

    builder = []
    for verb, icon in [
        ("search", "Search"), ("install", "Download"),
        ("reinstall", "Refresh"), ("remove", "Close"),
        ("show", "File"), ("files", "Folder"), ("request", "Upload"),
    ]:
        builder.append(copy_button(
            "Copy " + verb, icon, {"template": "pkg %s {package}" % verb}))

    whole = []
    for command, icon in [
        ("update", "Refresh"), ("upgrade", "Upload"),
        ("list", "Layers"), ("list-installed", "Check"),
        ("clean", "Storage"), ("repair", "Pulse"),
        ("queue", "Clock"), ("channel", "Branch"),
        ("version", "File"), ("help", "Search"),
    ]:
        whole.append(copy_button("Copy " + command, icon, "pkg " + command))

    nodes = [
        {"type": "section", "title": "Signed packages for the native prefix"},
        {"type": "text", "text": (
            "Extension prepares the exact command. Terminal does the real "
            "work: pkg wraps apt and dpkg, verifies the signed index and "
            "every package checksum, resolves dependencies, writes a "
            "receipt and rolls back on failure. No button here pretends "
            "to install by itself.")},
        {"type": "keyValue", "label": "Core status",
         "value": "Internal core, always present, not an add on"},
        {"type": "keyValue", "label": "Core commands",
         "value": "usr/bin/pkg, apt, dpkg, pip, python, node, agt-distro, apt-distro, proot-distro"},
        {"type": "keyValue", "label": "Engine home",
         "value": "usr/libexec/agt-pkg, agt-distro and agt-shell"},
        {"type": "keyValue", "label": "Channel", "value": "stable"},
        {"type": "keyValue", "label": "Engine",
         "value": "pkg wraps apt and dpkg"},
        {"type": "keyValue", "label": "Prefix",
         "value": "/data/data/com.novainc.agt/files/usr"},
        {"type": "keyValue", "label": "Catalog snapshot",
         "value": "24 Dec 2026, %d packages, verify live with pkg update then pkg list" % len(catalog)},
        button("Open terminal", "Console", {"type": "nav.console"}),
        button("Open dashboard terminal", "Globe",
               {"type": "url.open", "url": "https://agt.novamail.store/terminal"}),
        {"type": "divider"},
        {"type": "section", "title": "Package command builder"},
        {"type": "text", "text": (
            "Pick a package from the signed native catalog snapshot. Each "
            "button copies the exact terminal command for that package. "
            "Paste it in the terminal to run it.")},
        {"type": "field", "id": "package",
         "label": "Package from index snapshot", "kind": "select",
         "initial": "jq", "required": True,
         "options": [name for name, _version in catalog]},
        {"type": "monoText",
         "text": {"template": "Selected: {package}    Example: pkg install {package}"}},
        grid(builder),
        {"type": "divider"},
        {"type": "section", "title": "Whole index commands, tap to copy"},
        grid(whole),
        {"type": "divider"},
        {"type": "section", "title": "Python commands, tap to copy"},
        {"type": "copyText", "text": "pip --version"},
        {"type": "copyText", "text": "python3 -m pip --version"},
        {"type": "copyText", "text": "python3 -m venv ~/myvenv"},
        {"type": "copyText",
         "text": "~/myvenv/bin/python -m pip install requests"},
        {"type": "copyText", "text": "~/myvenv/bin/python your_script.py"},
        {"type": "divider"},
        {"type": "section", "title": "Distro layer, tap to copy"},
        {"type": "text", "text": (
            "Alpine, Ubuntu and Debian run through proot with fake root, "
            "isolated rootfs storage and explicit home bind at /home/agt. "
            "Extension copies exact commands. Terminal does install, "
            "login and package manager work inside each distro.")},
        {"type": "text", "text": (
            "Forgiving names work too: apt-distro and proot-distro point "
            "to agt-distro, and alphine is accepted for alpine.")},
        {"type": "copyText", "text": "command -v pkg apt dpkg pip python3 node agt-distro apt-distro proot-distro"},
        {"type": "copyText", "text": "agt-shell-setup"},
        {"type": "copyText", "text": "apt-distro list"},
        {"type": "copyText", "text": "apt-distro login alphine"},
        {"type": "copyText", "text": "proot-distro login alpine"},
        {"type": "copyText", "text": "agt-distro install alpine"},
        {"type": "copyText", "text": "agt-distro login alpine"},
        {"type": "copyText", "text": "agt-distro proof alpine"},
        {"type": "copyText", "text": "agt-distro install ubuntu"},
        {"type": "copyText", "text": "agt-distro login ubuntu"},
        {"type": "copyText", "text": "agt-distro proof ubuntu"},
        {"type": "copyText", "text": "agt-distro install debian"},
        {"type": "copyText", "text": "agt-distro login debian"},
        {"type": "copyText", "text": "agt-distro proof debian"},
        {"type": "copyText", "text": "agt-distro backup alpine"},
        {"type": "copyText", "text": "agt-distro remove alpine"},
        {"type": "divider"},
        {"type": "section", "title": "Shell advancement, tap to copy"},
        {"type": "text", "text": (
            "Advanced bash profile gives native or distro prompt context, "
            "persistent history, aliases, color, MANPATH, editor, UTF8, "
            "completion for pkg, apt, dpkg, pip, agt-distro, apt-distro, proot-distro and git, plus "
            "command not found guidance. Fresh terminal loads it after setup.")},
        {"type": "copyText", "text": "agt-shell-setup && exec bash -l"},
        {"type": "copyText", "text": "hash -r; exec bash -l"},
        {"type": "copyText", "text": "command -v pkg apt dpkg pip python3 node agt-distro apt-distro proot-distro; pkg version; echo $PATH"},
        {"type": "copyText", "text": "type ll; alias grep; echo $PS1; echo $EDITOR; echo $MANPATH"},
        {"type": "copyText", "text": "tmux new -s agt"},
        {"type": "copyText", "text": "pkg config"},
        {"type": "copyText", "text": "pkg config maintainer-scripts prompt"},
        {"type": "copyText", "text": "pkg source-list"},
        {"type": "divider"},
        {"type": "collapsible",
         "title": "Native catalog, index snapshot 24 Dec 2026",
         "open": False,
         "children": [
             {"type": "text", "text": (
                 "Snapshot only, not a live claim. Verify live in the "
                 "terminal with pkg update, then pkg list and "
                 "pkg list-installed.")}] + [
             {"type": "keyValue", "label": name, "value": version}
             for name, version in catalog]},
        {"type": "section", "title": "Safety"},
        {"type": "checkList", "items": [
            "Protected core removal needs explicit owner override --allow-protected-core",
            "Failed transactions roll back from snapshot, journal and receipt",
            "Package payload paths stay inside the AGT prefix",
            "Package work is locked and runs at low priority",
            "Deployments, NovaBase, dashboard state and deliberate stops are not touched",
            "Stable channel only here. Testing stays reserved for Developer Options later",
            "Distro rootfs stays isolated, home bind is explicit at /home/agt",
            "OpenSSH is unavailable in this build"]},
        {"type": "banner", "kind": "info", "text": (
            "Honest limit: this spec grammar has no shell action, no "
            "package action and no prefix file reader, so Extension "
            "cannot show a live package queue or log and cannot install "
            "with one tap. It shows internal core status, opens the real "
            "terminal and copies exact commands.")},
    ]
    feature = {
        "id": "packages", "title": "Packages", "icon": "Squares",
        "version": 5, "requires": {},
        "nodes": nodes,
    }
    out = os.path.join(ROOT, "packages", "spec", "packages-feature.json")
    with open(out, "w", encoding="utf-8") as handle:
        json.dump(feature, handle, indent=1, sort_keys=True)
        handle.write("\n")
    print("packages feature v5 catalog %d nodes %d bytes %d" % (
        len(catalog), len(nodes), os.path.getsize(out)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
