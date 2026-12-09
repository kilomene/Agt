<p align="center">
  <img src="assets/icon/agt-icon.jpg" width="120" alt="AGT app icon">
</p>

# AGT

**Your phone is the server.**

AGT is an Android app that turns an ordinary phone into a real Linux hosting
server. Install it, and the phone can host bots, web servers, APIs, small
game servers, scheduled jobs, and AI agent workloads around the clock, with
public web addresses, automatic restarts, and an AI agent connected to it
that can deploy and operate everything for you.

AGT is a Nova Inc project, created by Zenas Ayansipe Olatunde.

## What AGT does, in plain words

A server is just a computer that stays on and answers requests. AGT makes a
phone into that computer:

- It carries a full Linux layer inside the app: a real shell, real programs
  (bash, Python, Git, curl, Node.js, BusyBox), all built for the phone.
- It runs your programs as **deployments** and supervises them. If one
  crashes, AGT restarts it. If the phone reboots, AGT brings everything back.
- It gives each deployment a public address on the web, so people and
  services can reach what you host without you opening any router ports.
- It connects to an AI agent over a signed job channel. The agent can deploy
  code, run commands, read logs, and manage the server for you, while every
  job is checked against a key you paired and approved on the phone itself.
- It is built to never sleep: it holds through the lock screen, the
  background, and network drops, and reconnects on its own without limit.

## The app, screen by screen

The pictures below come from the AGT design kit, the exact design the app is
built to: matte black, AGT gold, and an emerald status light, with a bottom
bar of five tabs: Host, Deploy, Console, Agent, Extension. Templates still
lives inside the app; the fifth bar slot belongs to Extension, the server
experience home described below.

### 1. Host

![Host screen](docs/images/screen-host.png)

The home screen: the phone as a server, at a glance. It shows whether the
host is online, which phone it is, how long it has been up, and the live
state of the three connections that keep it reachable (Cloudflare, Firebase,
PocketBase, explained below). Think of it as the dashboard of your server: if
anything needs attention, it shows here first.

### 2. Deployments

![Deployments screen](docs/images/screen-deployments.png)

Every program you host lives here as a deployment card: its name, what it
runs on (for example Node or Python), whether it is RUNNING or STOPPED, its
port, its public address, how many times AGT has restarted it, and how long
it has been up. Each card has quick restart and stop controls, and the gold
button at the bottom starts a new deployment.

### 3. Deployment Detail

![Deployment detail screen](docs/images/screen-deployment-detail.png)

Tap any deployment and you get its full page: public address and port, live
streaming logs, and the full set of controls (restart, stop, remove). This
is where you watch what a hosted program is actually doing, line by line, as
it happens.

### 4. Linux Console

![Console screen](docs/images/screen-console.png)

A real Linux terminal inside the app, not a simulation. This is a live shell
into the phone's own Linux layer: you can type commands, install and run
tools, edit files, and work exactly as you would on a Linux server. The
shell is a persistent process owned by the app's background service, so your
session stays alive when you leave the screen, lock the phone, or switch
apps, and you can hold more than one session at once.

### 5. Agent

![Agent screen](docs/images/screen-agent.png)

This screen shows the AI agent paired to this host: who it is, whether it is
live, and how long it has been connected. Pairing is deliberate: an agent can
only work on a phone whose owner has admitted its key on this screen, and
the owner can revoke it here at any time. Each admitted agent also gets its
own private vault inside the app, where its secrets are stored encrypted and
injected into its deployments. One agent's vault is never visible to another.

### 6. New Deployment

![New deployment screen](docs/images/screen-new-deployment.png)

The form for putting something new on the server. Give it a name, choose a
source (a Git address, an uploaded bundle, an agent job, or a template),
pick a port and a start command, and AGT takes it from there: the deployment
is supervised from the first second, gets its public address, and appears in
the Deployments list.

### 7. Templates

![Templates screen](docs/images/screen-templates.png)

Ready made starting points for common things people host: bots, small web
servers, APIs, scheduled jobs, and more. Every template is tuned for low
power and low bandwidth, because the server is a phone. Pick one, and the
New Deployment form arrives mostly filled in.

### 8. Extension

The server experience home. It opens on the live state of the server
itself: how many deployments are running, how many jobs the host has
recorded, which spec version is live, and the searchable list of services.
From there it leads to the full services list with start, stop and restart,
the live logs, the deployment timeline, a storage explorer, resource
graphs drawn from real counts, a status widgets board, the app library,
the searchable service registry, a dependencies view, and two faces made
for a phone left on a desk: Dock mode, a big type status face, and Kiosk
mode, a clean status board. Every figure on these screens is read from the
app's own live state. Nothing is filled in with a guess.

## How it works

AGT stands on three legs, each doing one job:

- **Cloudflare** carries the public traffic. A tunnel from the phone to
  Cloudflare means deployments get public addresses with HTTPS, with no
  inbound port opened on the phone and no public IP needed.
- **Firebase** is the doorbell and the presence light. It wakes the app the
  moment an agent sends work, and shows whether the host is online. It
  carries no data of record.
- **PocketBase** is the database of record and the job channel, and it
  lives inside the app itself. AGT carries its own small database server,
  called the desk: the mailbox for signed agent jobs, the report desk for
  telemetry and host state, the store for feature specs, and the record of
  deployments and their logs. The agent reaches the desk through the
  Cloudflare tunnel, and the app subscribes to the desk for changes instead
  of polling a cloud database on a timer. There is no database account, no
  outside service that can be switched off, and nothing metered.

Earlier builds of AGT stood on Supabase for this job. That leg is retired:
PocketBase replaces it completely, because the workload was always light
and the polling pattern against a metered cloud service was the only heavy
thing about it.

Here is the whole flow, from an agent deciding to run something to the world
reaching it:

```mermaid
flowchart LR
    A["AI agent"] -->|"signed job"| S[("PocketBase desk<br/>inside the app")]
    F["Firebase<br/>doorbell"] -->|"wakes the app"| APP
    S --> APP["AGT app<br/>on the phone"]
    APP -->|"runs and supervises"| D["Deployments<br/>and Linux shell"]
    D -->|"local port"| T["Cloudflare tunnel"]
    T -->|"public address"| W["The open web"]
    APP -->|"telemetry and state"| S
```

Step by step, a deployment going live looks like this:

1. An agent sends a signed deploy job, or the owner fills in the New
   Deployment form on the phone.
2. Firebase rings the doorbell, so the app reacts at once, not on a timer.
3. AGT prepares the deployment inside its Linux layer and starts it under
   the supervisor.
4. The supervisor watches it from the first second: crashes are restarted
   with backoff, and the deployment is restored after any reboot.
5. The Cloudflare tunnel publishes it at its own address, in the form
   `name-agt.novamail.store` on the Nova Inc setup, and the world can reach
   it over HTTPS.
6. Logs, state, and telemetry stream back to the app and its desk, so
   the owner and the agent always see the truth of what is running.

## The deployment platform

The deployment engine grew from a supervisor into a small platform:

- **Runtime detection.** When a deployment arrives, AGT reads its files and
  names its stack on its own: Node.js, Bun, Deno, Python, Go, PHP, Ruby,
  Rust or Java, with the package manager chosen from the lockfiles it finds.
  It derives install, build and start commands only where the files
  honestly support them, and guesses at nothing.
- **Runtime provisioning.** Runtimes themselves can be installed and removed
  as signed jobs. A payload is hashed against its pin before anything is
  unpacked, probed in a staging tree, and only then swapped into place, so
  a bad payload never disturbs the runtime that is already working.
- **Triggers.** A git deployment can watch its own repository and redeploy
  when the head moves, from GitHub or from GitLab alike. Deployments can
  also be redeployed by a deploy hook job carrying a scoped token that is
  minted on the phone, stored only as a hash, and revocable by minting a
  new one. A redeploy downloads beside the live tree and swaps only when
  the new tree is whole, so a failed download never takes a running
  service down.
- **Environment profiles.** Every deployment can carry named profiles
  (development, staging, production, or its own names) and switch between
  them. The switch merges the profile over the deployment's own values,
  vault secrets still merge last, and a running deployment restarts only
  when its effective environment truly changed.
- **Load balancing.** Deployments can stand together in a named instance
  group behind one local port. The balancer walks the group in rotation,
  resolves the live instance ports fresh for every connection, and falls
  through to the next instance when one refuses.
- **Installation progress.** Every install the phone performs (add ons,
  runtimes, git deployments) writes a progress record as it goes: the
  stages it declared, where it stands, a percent only where a real
  denominator exists, and the failing stage and reason when one fails.
- **Update all.** One signed job walks add ons against their registered
  update candidates, runtimes against their recorded sources, and git
  deployments against their upstream heads, and reports each item on its
  own: updated, already current, not checkable with its reason, or failed
  with its reason. One failure never stops the walk.

## MacroPads

A macro is a named command the owner defines once and runs with one tap.
Macros are defined and deleted over the signed job plane by the main agent
only, run through the ownership gate, and every run is logged under its own
name with the output passed through the vault redactor first, so a secret
can never land in a macro log. Macros run from the app, from the job plane,
and from the web dashboard.

## The web dashboard

AGT also serves a full web dashboard from the phone itself, reached at
`agt.novamail.store` through the tunnel. It is the owner's window into the
server from any browser, anywhere: when the phone is home and the owner is
travelling, the server is still in front of them. It is also a second road
in for the agent when its usual road is down.

The dashboard is guarded by a password the owner sets, and the password is
never stored. What is stored is the output of a chain: a fresh salt,
PBKDF2 with HmacSHA256 at 600,000 iterations, a Base64 encoding, and a
SHA-256 digest over the two, compared in constant time at sign in. Until a
password is set the dashboard answers every road with a locked notice.
There is no default password and no open mode.

Its sections, each one reading or acting on the phone's real state:

- **Overview.** An online hero card, the live device figures (CPU load,
  battery temperature, network rates, battery, memory and storage, each
  drawn only when the phone truly reports it), and a Connections row
  showing the live state of the Cloudflare tunnel, Firebase and the
  PocketBase desk.
- **Deployments.** Every deployment with start, stop and restart, and a
  New deployment button that opens its own form page and deploys through
  the same engine the app and the job plane use.
- **Add ons.** Installed packages with their update candidates, install
  from a URL against its sha256 pin, and remove.
- **Registry.** Deployments and add ons together as registered services,
  searchable.
- **Agents.** Every admitted agent, and a page per agent with its own
  deployments, its recent jobs, and its desktop and watch links, resolved
  live for that agent and shown only on that page to the signed in owner.
- **Installations.** The install progress records, stage by stage.
- **Updates.** The update all walk, run from the page, with the per item
  outcome list of the most recent run.
- **MacroPads.** The macros on the phone, each runnable from the page.
- **Logs and Timeline.** Deployment logs, the feature action log, and the
  host timeline.
- **Resources.** Charts of CPU, network and memory, drawn on the server
  from the samples the dashboard itself collects as its pages are viewed.
- **Storage.** A read only explorer over the shared folders and the
  deployment and agent roots.
- **Databases.** The SQLite databases the hosted apps keep, opened read
  only: their tables, their rows a page at a time, and a query box that
  accepts a single SELECT statement and nothing else.
- **Domains.** Every address the phone answers to, as its own stores carry
  them. DNS records are created by the publisher off the phone; the page
  itself never touches DNS.
- **Extension and Dock.** The server experience home on the web, and the
  Dock face: big type, glanceable, refreshing itself, made for a phone
  standing on a desk as a dedicated server status display.
- **Terminal.** A real shell in the phone's Linux layer, one per sign in,
  with connect and disconnect controls. It closes on sign out, on idle,
  and when the dashboard stops.
- **Settings.** Four color themes, a sidebar or top bar layout, the choice
  of which metric cards the Overview shows, the live sessions with sign
  out everywhere else, and the dashboard password change.

The dashboard is built the deliberate way: pages are rendered on the
server, there is no JavaScript and no external asset anywhere, and every
value is escaped before it reaches a page. Its motion is all in the
stylesheet: cards rise in, bars fill, the online light breathes, and on a
phone width screen the navigation becomes a side menu that slides in over
a dimmed page, the same sections in the same groups as the desktop side
bar.

## FeatureHost: new features without a new app

This branch adds FeatureHost, a way for AGT to gain new features without
rebuilding or reinstalling the app.

A feature here is not code. It is a small signed document, called a feature
spec, that describes a panel: a title, some text and status rows, a field or
two, and buttons. The app already knows how to draw panels and how to carry
out a short, closed list of safe actions. A spec can only arrange what the
app already knows; it can never bring new code with it, and it can never
reach the shell.

How a feature arrives:

1. A spec is signed with the owner's main key (Ed25519) and published to the
   spec store, which lives in the PocketBase desk. No other key is
   accepted: not an admitted agent's key, not any other signature.
2. The app fetches it, checks the signature and the document hash, and
   checks its version against the highest version it has ever accepted.
   Versions only move forward. A tampered, wrongly signed, or older spec is
   rejected whole, and the app keeps running on the last good one.
3. An accepted feature appears in the app where the spec arranges it, in
   the bottom bar tabs and screens the shell carries. Tapping it opens its
   panel inside the app.

What a panel can do is deliberately small:

- Show sections, text, status rows, and values drawn from the app's own
  live state (which deployments and add-ons are present).
- Run read-only capabilities the app ships with.
- Start, stop, restart, or snapshot a deployment, always after asking the
  owner to confirm on screen.
- Jump to the console or to a deployment, or open one fixed HTTPS address
  that was written into the spec when it was authored.

The first feature shipped this way is **Watch Sessions**. An agent working
in a browser or a desktop session on the phone can be watched live through a
private link. The Watch Sessions panel asks which agent, then shows that
agent's current watch link and desktop link. Those links are treated as
secrets: they appear only on screen, only after an explicit tap, and they
are never logged, stored, or sent anywhere by the app.

A feature can also be switched off remotely: a newer signed spec that lists
it as disabled takes effect as soon as the app accepts it, and a later spec
can switch it back on. If no valid spec is available at all, the Features
section simply does not appear, and the rest of the app is unaffected.

FeatureHost is additive. It changes nothing about how deployments, the
shell, or the agent channel work, and this branch is not merged into the
main line yet.

## AGT and Termux: the difference

People ask, so here it is plainly.

**AGT is not Termux, does not use Termux, and depends on no Termux code or
Termux packages.** Nothing from Termux is inside this app.

What the two share is a *way of building*, and only that. Termux proved that
a real Linux userland can be compiled from source to live inside an Android
app's own private folder (its prefix) and run as ordinary app processes, with
no root and no system changes. AGT's Linux layer is built the same way:
every program in it, bash, BusyBox, Python, Git, curl, Node.js and the rest,
was compiled from source for AGT's own prefix, and the whole layer ships
inside the app and answers to the app alone.

The purpose is different, and that is the real distinction:

- Termux is a terminal environment for a person sitting at the phone: a
  workshop for your own hands.
- AGT is a hosting server that happens to live on a phone: supervised
  deployments, public addresses, an always on background service, and a
  signed channel for AI agents to operate it. The console is one screen of
  five, not the whole product.

AGT also replaces the older Termux based stack this project started from.
That stack is retired. This app is the native successor, written from the
ground up.

## Run your own AGT

This repository is public so anyone can study it and fork it. A fork is a
full copy you own: build it with your own backend accounts and it becomes
your own server platform, separate from Nova Inc's.

To build your own you need:

- No database account at all. The PocketBase desk is built into the app
  and sets itself up on first start, on the phone, under the app's own
  superuser lock.
- Your own Firebase project (the doorbell and presence).
- Your own Cloudflare tunnel (the public entry).
- Your own signing key for your builds.

These are supplied to the build as secrets (see `.github/workflows/build.yml`
for the exact list). Nothing in the code points a fork at Nova Inc's
accounts: the configuration is injected at build time, never committed.

**About the official build download:** there is none, by design. This
repo's GitHub Action publishes no downloadable artifacts at all. The built
app is encrypted the moment it is built and held in that locked form on a
separate delivery branch, and only Nova Inc holds the key that opens it.
This is because the official build carries Nova Inc's own backend
configuration. The code is open to fork; the company's running app is not a
public download. If you want AGT, fork the repo and build yours.

## Copyright and license

AGT is copyrighted work.

Copyright (c) 2026 Zenas Ayansipe Olatunde and Nova Inc. All rights are held
by the copyright owners, and the software is licensed under the MIT License
(see [LICENSE](LICENSE)).

In plain words: you may fork this repository, study it, build on it, and run
your own. What you may not do is claim the work as your own, remove the
copyright notices, or present yourself as its author. Every copy or
substantial portion must keep the copyright and license notices, as the
license states. Fork it and build something of yours on it; the original
remains its author's.

## Status

AGT is live and in daily use: version 1.7.0 is installed on the owner's
phone, hosting real deployments, with its Linux shell, agent channel, and
public routing all proven on device. The deployment platform build, with
the PocketBase desk, the web dashboard, triggers, environment profiles,
load balancing, runtime provisioning, MacroPads, the dashboard terminal,
installation progress and update all, is built and proven in CI on its
branch and is waiting on the owner's install to go live on the phone. The
Supabase leg still compiled into the phone's current build stays dormant
in the new one until the desk is proven live on the device, and then it
comes out for good.
