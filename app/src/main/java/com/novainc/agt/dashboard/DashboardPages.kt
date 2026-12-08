package com.novainc.agt.dashboard

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** HTML escaping: every value that reaches a page passes
 * through here first, with no exceptions, so a hostile
 * deployment name (or log line, or trigger source) renders
 * as text and never as markup. */
object Html {
    fun esc(value: String): String {
        val out = StringBuilder(value.length)
        for (c in value) {
            when (c) {
                '&' -> out.append("&amp;")
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '"' -> out.append("&quot;")
                '\'' -> out.append("&#39;")
                else -> out.append(c)
            }
        }
        return out.toString()
    }
}

/**
 * The dashboard's pages (deploy platform, items 15 to 17),
 * rendered on the server as complete HTML documents with no
 * external assets: the CSS is inline, the icons are hand
 * drawn inline SVG paths, and there is no JavaScript at all,
 * so a page works the moment its bytes arrive.
 *
 * Design: the AGT standard. Dark theme is matte black
 * 0A0A0B on surface 141416 with gold D9A62E and gold soft
 * F2C14E, emerald 34D399, amber F5B544, danger E5534B, text
 * F5F2EA and dim 9A97A3. The light theme keeps the same
 * layout and the same gold accent darkened for contrast on
 * the app's own text colour used as its ground. The theme
 * rides a data-theme attribute the settings record chooses;
 * both themes' variables live in the one stylesheet, so a
 * switch is a re-render, never a different page.
 *
 * Layouts: one markup for phone and desktop widths. The
 * content column caps at 1060px, the status cards flow in an
 * auto fitting grid, the deployments table scrolls sideways
 * inside its own wrapper rather than breaking the page, and
 * under 640px the header stacks and the navigation becomes
 * a five column grid of full height tap targets.
 */
object DashboardPages {

    // ---- shared shell ----

    private fun icon(paths: String): String =
        """<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">$paths</svg>"""

    private val ICON_HOME = icon(
        """<path d="M3 11.5 12 4l9 7.5"/><path d="M5.5 9.8V20h13V9.8"/>"""
    )
    private val ICON_LAYERS = icon(
        """<path d="M12 3l9 5-9 5-9-5 9-5z"/><path d="M3 13l9 5 9-5"/>"""
    )
    private val ICON_LOGS = icon(
        """<circle cx="4" cy="6" r="0.5"/><circle cx="4" cy="12" r="0.5"/><circle cx="4" cy="18" r="0.5"/><path d="M8 6h13M8 12h13M8 18h13"/>"""
    )
    private val ICON_CLOCK = icon(
        """<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>"""
    )
    private val ICON_TERMINAL = icon(
        """<path d="M5 5l7 7-7 7"/><path d="M13 19h7"/>"""
    )
    private val ICON_LOCK = icon(
        """<path d="M5 11h14v10H5z"/><path d="M8 11V8a4 4 0 0 1 8 0v3"/>"""
    )
    private val ICON_SUN = icon(
        """<circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M2 12h2M20 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4"/>"""
    )
    private val ICON_MOON = icon(
        """<path d="M20 13.5A8 8 0 1 1 10.5 4 6.5 6.5 0 0 0 20 13.5z"/>"""
    )
    private val ICON_OUT = icon(
        """<path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4"/><path d="M16 17l5-5-5-5"/><path d="M21 12H9"/>"""
    )

    private const val CSS = """
:root{--bg:#0A0A0B;--surface:#141416;--gold:#D9A62E;--gold-soft:#F2C14E;--emerald:#34D399;--amber:#F5B544;--danger:#E5534B;--text:#F5F2EA;--dim:#9A97A3;--border:#26262B;--pre:#0A0A0B}
[data-theme="light"]{--bg:#F5F2EA;--surface:#FFFFFF;--gold:#8A6408;--gold-soft:#8A6408;--emerald:#0E7A55;--amber:#8A5A00;--danger:#C22E42;--text:#17171A;--dim:#5C5A66;--border:#D8D2C2;--pre:#EFEAE0}
*{box-sizing:border-box}
html,body{margin:0;padding:0}
body{background:var(--bg);color:var(--text);font-family:-apple-system,"Segoe UI",Roboto,"Helvetica Neue",Arial,sans-serif;font-size:16px;line-height:1.45}
header{position:sticky;top:0;background:var(--surface);border-bottom:1px solid var(--border);z-index:5}
.bar{max-width:1060px;margin:0 auto;padding:10px 16px;display:flex;align-items:center;gap:14px;flex-wrap:wrap}
.brand{display:flex;align-items:center;gap:9px;font-weight:700;letter-spacing:.04em;color:var(--gold);font-size:18px}
.brand svg{width:24px;height:24px}
nav{display:flex;gap:4px;flex:1;flex-wrap:wrap}
nav a{display:flex;align-items:center;gap:7px;color:var(--dim);text-decoration:none;padding:8px 12px;border-radius:10px;font-size:15px}
nav a svg{width:18px;height:18px}
nav a.active{color:var(--gold-soft);background:var(--bg)}
nav a:hover{color:var(--text)}
.actions{display:flex;gap:6px;align-items:center}
.icon-btn{display:flex;align-items:center;justify-content:center;width:38px;height:38px;border-radius:10px;border:1px solid var(--border);background:var(--bg);color:var(--dim);cursor:pointer;padding:0}
.icon-btn svg{width:19px;height:19px}
.icon-btn:hover{color:var(--gold-soft)}
main{max-width:1060px;margin:0 auto;padding:22px 16px 44px}
h1{font-size:24px;margin:0 0 4px}
.sub{color:var(--dim);margin:0 0 20px;font-size:14px}
.cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(170px,1fr));gap:12px}
.card{background:var(--surface);border:1px solid var(--border);border-radius:14px;padding:16px}
.card .label{color:var(--dim);font-size:13px;text-transform:uppercase;letter-spacing:.06em}
.card .num{font-size:30px;font-weight:700;color:var(--gold-soft);margin-top:4px}
.card .val{font-size:19px;font-weight:600;margin-top:4px;word-break:break-all}
.note{color:var(--dim);font-size:13px;margin-top:18px}
.table-wrap{overflow-x:auto;background:var(--surface);border:1px solid var(--border);border-radius:14px}
table{border-collapse:collapse;width:100%;min-width:640px}
th,td{text-align:left;padding:11px 14px;border-bottom:1px solid var(--border);font-size:14px;vertical-align:top}
th{color:var(--dim);font-size:12px;text-transform:uppercase;letter-spacing:.06em}
tr:last-child td{border-bottom:none}
.badge{display:inline-block;padding:2px 9px;border-radius:999px;font-size:12px;font-weight:600;border:1px solid var(--border)}
.badge.ok{color:var(--emerald)}
.badge.warn{color:var(--amber)}
.badge.bad{color:var(--danger)}
.badge.dim{color:var(--dim)}
pre{background:var(--pre);border:1px solid var(--border);border-radius:12px;padding:13px 14px;overflow-x:auto;white-space:pre-wrap;word-break:break-word;font-family:ui-monospace,Menlo,Consolas,monospace;font-size:12.5px;line-height:1.5;margin:0 0 18px}
h3{margin:20px 0 8px;font-size:16px}
.timeline{list-style:none;margin:0;padding:0}
.timeline li{background:var(--surface);border:1px solid var(--border);border-radius:12px;padding:12px 14px;margin-bottom:10px}
.timeline .when{color:var(--dim);font-size:12.5px}
.timeline .what{font-weight:600;margin-top:2px}
.timeline .detail{color:var(--dim);font-size:14px;word-break:break-word}
.center{max-width:430px;margin:8vh auto 0}
.panel{background:var(--surface);border:1px solid var(--border);border-radius:16px;padding:26px 24px;text-align:center}
.panel .lock{width:44px;height:44px;color:var(--gold);margin:0 auto 10px}
.panel .lock svg{width:44px;height:44px}
.panel h1{font-size:21px}
.panel p{color:var(--dim);font-size:14.5px}
.panel form{margin-top:18px;text-align:left}
label{display:block;font-size:13px;color:var(--dim);margin-bottom:6px}
input[type=password]{width:100%;padding:12px;border-radius:10px;border:1px solid var(--border);background:var(--bg);color:var(--text);font-size:16px}
.term-form{display:flex;gap:8px;margin-top:4px}
.term-form input[type=text]{flex:1;min-width:0;padding:12px;border-radius:10px;border:1px solid var(--border);background:var(--surface);color:var(--text);font-size:15px;font-family:ui-monospace,Menlo,Consolas,monospace}
.term-form button.primary{width:auto;margin-top:0;padding:12px 22px}
button.primary{width:100%;margin-top:14px;padding:12px;border:none;border-radius:10px;background:var(--gold);color:#0A0A0B;font-size:16px;font-weight:700;cursor:pointer}
.error{color:var(--danger);font-size:14px;margin-top:12px;text-align:left}
.empty{color:var(--dim);background:var(--surface);border:1px solid var(--border);border-radius:12px;padding:16px}
@media (max-width:640px){
.bar{gap:8px;padding:10px 12px}
nav{order:3;flex-basis:100%;display:grid;grid-template-columns:repeat(5,1fr)}
nav a{flex-direction:column;gap:4px;font-size:12px;padding:8px 2px;justify-content:center}
main{padding:16px 12px 36px}
h1{font-size:21px}
.cards{grid-template-columns:repeat(2,1fr)}
.center{margin-top:4vh}
}
"""

    private fun themeForm(theme: String): String {
        val next = if (theme == DashboardSettingsAccess.THEME_LIGHT) {
            DashboardSettingsAccess.THEME_DARK
        } else {
            DashboardSettingsAccess.THEME_LIGHT
        }
        val iconSvg = if (next == DashboardSettingsAccess.THEME_LIGHT) ICON_SUN else ICON_MOON
        return """<form method="post" action="/theme"><input type="hidden" name="theme" value="$next"><button type="submit" class="icon-btn" aria-label="Switch theme">$iconSvg</button></form>"""
    }

    private fun shell(
        title: String,
        theme: String,
        active: String,
        authed: Boolean,
        body: String
    ): String {
        val nav = if (authed) {
            fun item(key: String, href: String, iconSvg: String, label: String): String {
                val cls = if (key == active) " class=\"active\"" else ""
                return """<a href="$href"$cls>$iconSvg<span>$label</span></a>"""
            }
            """<nav>""" +
                item("home", "/", ICON_HOME, "Home") +
                item("deployments", "/deployments", ICON_LAYERS, "Deployments") +
                item("logs", "/logs", ICON_LOGS, "Logs") +
                item("timeline", "/timeline", ICON_CLOCK, "Timeline") +
                item("terminal", "/terminal", ICON_TERMINAL, "Terminal") +
                "</nav>"
        } else {
            "<nav></nav>"
        }
        val signOut = if (authed) {
            """<form method="post" action="/signout"><button type="submit" class="icon-btn" aria-label="Sign out">$ICON_OUT</button></form>"""
        } else {
            ""
        }
        return """<!DOCTYPE html>
<html lang="en" data-theme="${Html.esc(theme)}">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${Html.esc(title)} · AGT Dashboard</title>
<style>$CSS</style>
</head>
<body>
<header><div class="bar">
<div class="brand">${ICON_LAYERS}<span>AGT</span></div>
$nav
<div class="actions">${themeForm(theme)}$signOut</div>
</div></header>
<main>$body</main>
</body>
</html>"""
    }

    // ---- pages ----

    /** The locked notice: what every page answers until a
     * password is set. Plain on purpose, and it carries no
     * data from any store. */
    fun locked(theme: String): String {
        val body = """<div class="center"><div class="panel">
<div class="lock">$ICON_LOCK</div>
<h1>Dashboard locked</h1>
<p>No password has been set on this phone yet, so the dashboard refuses every page. There is no default password and no open mode.</p>
<p>The owner sets the password through the signed job plane. Once it is set, this page is replaced by the sign in page.</p>
</div></div>"""
        return shell("Locked", theme, "", authed = false, body = body)
    }

    fun signIn(theme: String, error: String?): String {
        val errorHtml = if (error != null) {
            """<div class="error">${Html.esc(error)}</div>"""
        } else {
            ""
        }
        val body = """<div class="center"><div class="panel">
<div class="lock">$ICON_LOCK</div>
<h1>AGT Dashboard</h1>
<p>Enter the dashboard password to continue.</p>
<form method="post" action="/signin">
<label for="pw">Password</label>
<input type="password" id="pw" name="password" autocomplete="current-password" required>
<button type="submit" class="primary">Sign in</button>
$errorHtml
</form>
</div></div>"""
        return shell("Sign in", theme, "", authed = false, body = body)
    }

    fun home(status: HostStatus, theme: String): String {
        fun numCard(label: String, value: Int): String =
            """<div class="card"><div class="label">${Html.esc(label)}</div><div class="num">$value</div></div>"""
        val body = """<h1>Server status</h1>
<p class="sub">This phone, read from its own stores.</p>
<div class="cards">
${numCard("Deployments running", status.deploymentsRunning)}
${numCard("Deployments total", status.deploymentsTotal)}
${numCard("Jobs recorded", status.jobsTotal)}
${numCard("Add ons installed", status.addonsTotal)}
${numCard("Spec version", status.specVersion.toInt())}
<div class="card"><div class="label">Device</div><div class="val">${Html.esc(status.deviceId)}</div></div>
</div>
<p class="note">Every value on this page is read live from the phone's own stores, the same stores the telemetry reports.</p>"""
        return shell("Home", theme, "home", authed = true, body = body)
    }

    fun deployments(list: List<DashboardDeployment>, theme: String): String {
        val rows = if (list.isEmpty()) {
            """<tr><td colspan="6">No deployments on this phone yet.</td></tr>"""
        } else {
            list.joinToString("\n") { d ->
                val trigger = if (d.lastTriggerAt != null && d.lastTriggerAt > 0) {
                    "${d.lastTriggerSource ?: "trigger"} · ${formatTime(d.lastTriggerAt)}"
                } else {
                    "never"
                }
                val profile = d.activeProfile.ifEmpty { "none" }
                val address = if (d.slug.isNotEmpty()) "${d.slug}-agt.novamail.store" else "none"
                """<tr><td>${Html.esc(d.name)}</td><td><span class="badge ${statusClass(d.status)}">${Html.esc(d.status)}</span></td><td>${if (d.port > 0) d.port.toString() else "none"}</td><td>${Html.esc(address)}</td><td>${Html.esc(profile)}</td><td>${Html.esc(trigger)}</td></tr>"""
            }
        }
        val body = """<h1>Deployments</h1>
<p class="sub">${list.size} on this phone.</p>
<div class="table-wrap"><table>
<tr><th>Name</th><th>Status</th><th>Port</th><th>Address</th><th>Profile</th><th>Last trigger</th></tr>
$rows
</table></div>"""
        return shell("Deployments", theme, "deployments", authed = true, body = body)
    }

    fun logs(blocks: List<DeploymentLogBlock>, actionLines: List<String>, theme: String): String {
        val sb = StringBuilder()
        sb.append("<h1>Logs</h1>\n")
        if (blocks.isEmpty()) {
            sb.append("""<div class="empty">No deployment has written a log yet.</div>""")
        } else {
            for (block in blocks) {
                sb.append("<h3>").append(Html.esc(block.name)).append("</h3>\n")
                sb.append("<pre>").append(Html.esc(block.lines.joinToString("\n")))
                    .append("</pre>\n")
            }
        }
        sb.append("<h3>Action log</h3>\n")
        if (actionLines.isEmpty()) {
            sb.append("""<div class="empty">The action log is empty.</div>""")
        } else {
            sb.append("<pre>").append(Html.esc(actionLines.joinToString("\n"))).append("</pre>")
        }
        return shell("Logs", theme, "logs", authed = true, body = sb.toString())
    }

    fun timeline(events: List<TimelineEvent>, theme: String): String {
        val body = if (events.isEmpty()) {
            """<h1>Timeline</h1>
<p class="sub">Nothing recorded yet.</p>
<div class="empty">No exits and no deployment events have been recorded.</div>"""
        } else {
            val items = events.joinToString("\n") { e ->
                """<li><div class="when">${Html.esc(formatTime(e.at))}</div><div class="what">${Html.esc(e.title)}</div><div class="detail">${Html.esc(e.detail)}</div></li>"""
            }
            """<h1>Timeline</h1>
<p class="sub">App exits and deployment events, newest first.</p>
<ul class="timeline">
$items
</ul>"""
        }
        return shell("Timeline", theme, "timeline", authed = true, body = body)
    }

    /** The terminal page (deploy platform, item 24): the
     * session shell's transcript in a pre block, escaped
     * like every other value on every other page, and a
     * plain form that posts one command line back to the
     * same address. No JavaScript: the round trip is the
     * form post, and the answer is this page re-rendered
     * with the transcript as it then stands. The form is
     * offered only while a shell is live; a shell that
     * failed to start shows its failure and no form, since
     * there is nothing to run a command in. */
    fun terminal(view: TerminalView, theme: String): String {
        val sb = StringBuilder()
        sb.append("<h1>Terminal</h1>\n")
        sb.append(
            """<p class="sub">A shell in this phone's Linux layer, open """ +
                """for this sign in. It closes after 15 minutes idle, """ +
                """when you sign out, or when the dashboard stops.</p>"""
        ).append("\n")
        if (view.notice != null) {
            if (view.failed) {
                sb.append("""<div class="error">""")
                    .append(Html.esc(view.notice)).append("</div>\n")
            } else {
                sb.append("""<p class="note">""")
                    .append(Html.esc(view.notice)).append("</p>\n")
            }
        }
        if (view.transcript.isBlank()) {
            sb.append(
                """<div class="empty">Nothing has run in this shell yet.</div>"""
            ).append("\n")
        } else {
            sb.append("<pre>").append(Html.esc(view.transcript)).append("</pre>\n")
        }
        if (view.running) {
            sb.append(
                """<form method="post" action="/terminal" class="term-form">""" +
                    """<input type="text" name="command" autocomplete="off" """ +
                    """maxlength="${SessionTerminals.MAX_COMMAND_CHARS}" """ +
                    """aria-label="Command">""" +
                    """<button type="submit" class="primary">Run</button></form>"""
            ).append("\n")
        }
        return shell("Terminal", theme, "terminal", authed = true, body = sb.toString())
    }

    /** The plain failure page: a rendering or store failure
     * answers this, never a stack trace and never another
     * page's wording borrowed. */
    fun error(theme: String): String {
        val body = """<h1>Something failed</h1>
<p class="sub">The dashboard hit a failure while building this page. The failure is recorded in the phone's heartbeat log.</p>"""
        return shell("Error", theme, "", authed = false, body = body)
    }

    fun notFound(theme: String, authed: Boolean): String {
        val body = """<h1>Not found</h1>
<p class="sub">There is no page at this address on the dashboard.</p>"""
        return shell("Not found", theme, "", authed = authed, body = body)
    }

    /** The sign in page as it answers during a rate limit
     * cooling delay: the refusal and when to try again, and
     * no form, so a cooling source cannot keep guessing. */
    fun tooManyAttempts(theme: String, retryAfterSeconds: Long): String {
        val body = """<div class="center"><div class="panel">
<div class="lock">$ICON_LOCK</div>
<h1>Too many attempts</h1>
<p>Sign in is paused for this source after repeated failures. Try again in about $retryAfterSeconds seconds.</p>
</div></div>"""
        return shell("Sign in", theme, "", authed = false, body = body)
    }

    // ---- helpers ----

    /** Absolute UTC time, or "never" for a stamp that was
     * never recorded. */
    fun formatTime(ms: Long): String {
        if (ms <= 0) return "never"
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(ms)) + " UTC"
    }

    /** The badge colour class for one display status: the
     * supervisor's vocabulary is running, stopped, starting,
     * crashed and their kin. */
    fun statusClass(status: String): String = when {
        status == "running" -> "ok"
        status.contains("crash") || status.contains("error") ||
            status.contains("fail") -> "bad"
        status.contains("start") || status.contains("restart") -> "warn"
        else -> "dim"
    }
}
