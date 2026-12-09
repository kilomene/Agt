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
 * The dashboard's pages (deploy platform, items 15 to 17;
 * redesign, 2026-12-08), rendered on the server as complete
 * HTML documents with no external assets: the CSS is
 * inline, the icons are hand drawn inline SVG paths, and
 * there is no JavaScript at all, so a page works the moment
 * its bytes arrive.
 *
 * The redesign takes the shape the owner pointed at in the
 * Homedroid dashboard: a grouped sidebar (Overview, then
 * the services and data group, then the system group, with
 * the theme switch and sign out at the foot), a hero status
 * card on the Overview, and a grid of metric cards, each
 * with a small icon and label, a big value with a smaller
 * unit, and a progress bar or a sparkline with a caption.
 * The identity stays AGT's: dark theme is matte black
 * 0A0A0B on surface 141416 with gold D9A62E and gold soft
 * F2C14E, emerald 34D399, amber F5B544, danger E5534B, text
 * F5F2EA and dim 9A97A3. The light theme keeps the same
 * layout and the same gold accent darkened for contrast on
 * the app's own text colour used as its ground. The theme
 * rides a data-theme attribute the settings record chooses;
 * both themes' variables live in the one stylesheet, so a
 * switch is a re-render, never a different page.
 *
 * Metric cards render only for readings the device metrics
 * actually carry: a missing reading is a missing card,
 * never a card with an invented figure. Progress bar widths
 * are pure CSS from the real percent; sparklines are inline
 * SVG polylines generated here from the sampler's series.
 *
 * Layouts: one markup for phone and desktop widths. The
 * sidebar is a fixed column on wide screens and collapses
 * under the phone breakpoint to a stacked top block with a
 * grid nav; the content column caps at 1060px, the cards
 * flow in auto fitting grids, and the deployments table
 * scrolls sideways inside its own wrapper rather than
 * breaking the page.
 */
object DashboardPages {

    // ---- shared shell ----

    private fun icon(paths: String): String =
        """<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">$paths</svg>"""

    private val ICON_GRID = icon(
        """<rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/>"""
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
    private val ICON_CPU = icon(
        """<rect x="6" y="6" width="12" height="12" rx="2"/><path d="M9 2v3M15 2v3M9 19v3M15 19v3M2 9h3M2 15h3M19 9h3M19 15h3"/>"""
    )
    private val ICON_THERM = icon(
        """<path d="M10 4a2 2 0 0 1 4 0v9.3a4.5 4.5 0 1 1-4 0z"/><circle cx="12" cy="17.5" r="1.4"/>"""
    )
    private val ICON_NET = icon(
        """<path d="M7 3v14"/><path d="M4 14l3 3 3-3"/><path d="M17 21V7"/><path d="M14 10l3-3 3 3"/>"""
    )
    private val ICON_BATTERY = icon(
        """<rect x="2" y="8" width="17" height="9" rx="2"/><path d="M22 11.5v2"/><path d="M6 11.2v2.6"/>"""
    )
    private val ICON_MEMORY = icon(
        """<rect x="4" y="7" width="16" height="10" rx="2"/><path d="M8 7V4M12 7V4M16 7V4M8 20v-3M12 20v-3M16 20v-3"/>"""
    )
    private val ICON_STORAGE = icon(
        """<ellipse cx="12" cy="5.5" rx="8" ry="2.8"/><path d="M4 5.5v13c0 1.6 3.6 2.8 8 2.8s8-1.2 8-2.8v-13"/><path d="M4 12c0 1.6 3.6 2.8 8 2.8s8-1.2 8-2.8"/>"""
    )
    private val ICON_ARROW = icon(
        """<path d="M7 17 17 7"/><path d="M9 7h8v8"/>"""
    )

    private const val CSS = """
:root{--bg:#0A0A0B;--surface:#141416;--gold:#D9A62E;--gold-soft:#F2C14E;--emerald:#34D399;--amber:#F5B544;--danger:#E5534B;--text:#F5F2EA;--dim:#9A97A3;--border:#26262B;--pre:#0A0A0B}
[data-theme="light"]{--bg:#F5F2EA;--surface:#FFFFFF;--gold:#8A6408;--gold-soft:#8A6408;--emerald:#0E7A55;--amber:#8A5A00;--danger:#C22E42;--text:#17171A;--dim:#5C5A66;--border:#D8D2C2;--pre:#EFEAE0}
*{box-sizing:border-box}
html,body{margin:0;padding:0}
body{background:var(--bg);color:var(--text);font-family:-apple-system,"Segoe UI",Roboto,"Helvetica Neue",Arial,sans-serif;font-size:16px;line-height:1.45}
.layout{display:flex;align-items:stretch;min-height:100vh}
.side{width:252px;flex:0 0 252px;background:var(--surface);border-right:1px solid var(--border);padding:18px 14px;display:flex;flex-direction:column;gap:6px;position:sticky;top:0;height:100vh;overflow-y:auto}
.brand{display:flex;align-items:center;gap:9px;font-weight:700;letter-spacing:.04em;color:var(--gold);font-size:18px;padding:2px 8px 12px}
.brand svg{width:24px;height:24px}
.side nav{display:flex;flex-direction:column;gap:2px}
.side nav a{display:flex;align-items:center;gap:10px;color:var(--dim);text-decoration:none;padding:9px 10px;border-radius:10px;font-size:15px}
.side nav a svg{width:19px;height:19px;flex:0 0 19px}
.side nav a.active{color:var(--gold-soft);background:var(--bg)}
.side nav a:hover{color:var(--text)}
.nav-group{color:var(--dim);font-size:11.5px;text-transform:uppercase;letter-spacing:.08em;padding:15px 10px 5px}
.side-foot{margin-top:auto;display:flex;flex-direction:column;gap:2px;border-top:1px solid var(--border);padding-top:10px}
.side-foot form{margin:0}
.side-btn{display:flex;align-items:center;gap:10px;width:100%;background:none;border:none;color:var(--dim);font:inherit;font-size:15px;padding:9px 10px;border-radius:10px;cursor:pointer;text-align:left}
.side-btn svg{width:19px;height:19px;flex:0 0 19px}
.side-btn:hover{color:var(--gold-soft)}
.topbar{position:sticky;top:0;background:var(--surface);border-bottom:1px solid var(--border);z-index:5}
.topbar .bar{max-width:1060px;margin:0 auto;padding:10px 16px;display:flex;align-items:center;gap:14px}
.topbar .brand{padding:0}
.topbar .actions{margin-left:auto;display:flex;gap:6px;align-items:center}
.icon-btn{display:flex;align-items:center;justify-content:center;width:38px;height:38px;border-radius:10px;border:1px solid var(--border);background:var(--bg);color:var(--dim);cursor:pointer;padding:0}
.icon-btn svg{width:19px;height:19px}
.icon-btn:hover{color:var(--gold-soft)}
main{flex:1;min-width:0;width:100%;max-width:1060px;margin:0 auto;padding:26px 22px 48px}
main.plain{max-width:1060px}
h1{font-size:25px;margin:0 0 4px}
.sub{color:var(--dim);margin:0 0 20px;font-size:14.5px}
.section{font-size:17px;margin:24px 0 10px}
.hero{background:var(--surface);border:1px solid var(--border);border-radius:16px;padding:18px;margin-bottom:14px}
.hero-top{display:flex;align-items:center;gap:10px}
.dot{width:10px;height:10px;border-radius:50%;background:var(--emerald);flex:0 0 10px}
.hero-title{font-weight:700;font-size:17px}
.hero-sub{color:var(--dim);margin:8px 0 12px;font-size:14.5px}
.hero-link{color:var(--gold-soft);text-decoration:none;font-weight:600;font-size:15px;display:inline-flex;align-items:center;gap:7px}
.hero-link svg{width:16px;height:16px}
.hero-link:hover{color:var(--text)}
.metrics{display:grid;grid-template-columns:repeat(auto-fit,minmax(230px,1fr));gap:12px}
.metric{background:var(--surface);border:1px solid var(--border);border-radius:16px;padding:16px}
.metric-head{display:flex;align-items:center;gap:8px;color:var(--dim);font-size:14px}
.metric-head svg{width:18px;height:18px;color:var(--gold);flex:0 0 18px}
.metric-value{font-size:32px;font-weight:700;margin-top:8px;line-height:1.1}
.metric-value .unit{font-size:15px;font-weight:600;color:var(--dim);margin-left:5px}
.spark{width:100%;height:30px;display:block;margin-top:10px}
.track{height:7px;border-radius:99px;background:var(--bg);border:1px solid var(--border);margin-top:12px;overflow:hidden}
.fill{height:100%;background:var(--gold)}
.fill.green{background:var(--emerald)}
.fill.amber{background:var(--amber)}
.metric-cap{color:var(--dim);font-size:13px;margin-top:10px}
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
.log-block{background:var(--surface);border:1px solid var(--border);border-radius:14px;padding:14px 16px 2px;margin-bottom:14px}
.log-block h3{margin:2px 0 10px}
.log-block pre{background:var(--bg)}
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
@media (max-width:760px){
.layout{flex-direction:column}
.side{width:auto;flex:none;position:static;height:auto;border-right:none;border-bottom:1px solid var(--border);padding:12px}
.side .brand{padding-bottom:6px}
.side nav{display:grid;grid-template-columns:repeat(3,1fr)}
.nav-group{grid-column:1/-1;padding-top:10px}
.side nav a{flex-direction:column;gap:4px;font-size:12px;padding:8px 2px;justify-content:center;text-align:center}
.side-foot{flex-direction:row;flex-wrap:wrap}
.side-foot form{flex:1}
.side-btn{justify-content:center}
main{padding:18px 14px 36px}
h1{font-size:21px}
.metrics{grid-template-columns:repeat(2,1fr)}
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

    /** The sidebar's theme switch: the same post as the top
     * bar's icon button, drawn as a labelled row naming the
     * theme it switches to. */
    private fun themeSideForm(theme: String): String {
        val next = if (theme == DashboardSettingsAccess.THEME_LIGHT) {
            DashboardSettingsAccess.THEME_DARK
        } else {
            DashboardSettingsAccess.THEME_LIGHT
        }
        val iconSvg = if (next == DashboardSettingsAccess.THEME_LIGHT) ICON_SUN else ICON_MOON
        val label = if (next == DashboardSettingsAccess.THEME_LIGHT) "Light" else "Dark"
        return """<form method="post" action="/theme"><input type="hidden" name="theme" value="$next"><button type="submit" class="side-btn" aria-label="Switch theme">$iconSvg<span>$label theme</span></button></form>"""
    }

    private fun shell(
        title: String,
        theme: String,
        active: String,
        authed: Boolean,
        body: String
    ): String {
        val frame = if (authed) {
            fun item(key: String, href: String, iconSvg: String, label: String): String {
                val cls = if (key == active) " class=\"active\"" else ""
                return """<a href="$href"$cls>$iconSvg<span>$label</span></a>"""
            }
            val nav = """<nav>""" +
                item("home", "/", ICON_GRID, "Overview") +
                """<div class="nav-group">Services and data</div>""" +
                item("deployments", "/deployments", ICON_LAYERS, "Deployments") +
                item("logs", "/logs", ICON_LOGS, "Logs") +
                item("timeline", "/timeline", ICON_CLOCK, "Timeline") +
                """<div class="nav-group">System</div>""" +
                item("terminal", "/terminal", ICON_TERMINAL, "Terminal") +
                "</nav>"
            val signOut =
                """<form method="post" action="/signout"><button type="submit" class="side-btn" aria-label="Sign out">$ICON_OUT<span>Sign out</span></button></form>"""
            """<div class="layout"><aside class="side">
<div class="brand">${ICON_LAYERS}<span>AGT</span></div>
$nav
<div class="side-foot">${themeSideForm(theme)}$signOut</div>
</aside>
<main>$body</main></div>"""
        } else {
            """<header class="topbar"><div class="bar">
<div class="brand">${ICON_LAYERS}<span>AGT</span></div>
<div class="actions">${themeForm(theme)}</div>
</div></header>
<main class="plain">$body</main>"""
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
$frame
</body>
</html>"""
    }

    // ---- metric cards ----

    /** An inline SVG sparkline for one series, or nothing
     * when the series cannot draw one yet. The points are
     * generated numbers from MetricFormat, never page
     * data, so they need no escaping. */
    private fun sparkline(values: List<Double>, stroke: String): String {
        val points = MetricFormat.sparklinePoints(values)
        if (points.isEmpty()) return ""
        return """<svg class="spark" viewBox="0 0 100 28" preserveAspectRatio="none" aria-hidden="true"><polyline points="$points" fill="none" stroke="$stroke" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>"""
    }

    /** A pure CSS progress bar at a real percent. */
    private fun bar(percent: Double, fillClass: String): String =
        """<div class="track"><div class="fill $fillClass" style="width:${MetricFormat.barWidth(percent)}%"></div></div>"""

    private fun metricCard(
        iconSvg: String,
        label: String,
        value: String,
        unit: String,
        extra: String
    ): String =
        """<div class="metric"><div class="metric-head">$iconSvg<span>${Html.esc(label)}</span></div><div class="metric-value">${Html.esc(value)}<span class="unit">${Html.esc(unit)}</span></div>$extra</div>"""

    private fun caption(text: String): String =
        """<div class="metric-cap">${Html.esc(text)}</div>"""

    /** The Overview's metric cards, one per reading the
     * metrics actually carry, in the reference order: CPU,
     * temperature, network, battery, memory, storage. */
    private fun metricCards(metrics: DeviceMetrics): String {
        val cards = StringBuilder()

        metrics.cpuLoadPercent?.let { cpu ->
            val cap = metrics.cpuCores?.let { caption("$it cores") } ?: ""
            cards.append(
                metricCard(
                    ICON_CPU, "CPU load",
                    MetricFormat.oneDecimal(cpu), "%",
                    sparkline(metrics.cpuSeries, "var(--gold)") + cap
                )
            )
        }

        val tempValue = metrics.cpuTempC ?: metrics.batteryTempC
        if (tempValue != null) {
            val cap = when {
                metrics.cpuTempC != null && metrics.batteryTempC != null ->
                    caption("Battery ${MetricFormat.temp(metrics.batteryTempC)} °C")
                metrics.cpuTempC != null -> caption("CPU temperature")
                else -> caption("Battery temperature")
            }
            cards.append(
                metricCard(
                    ICON_THERM, "Temperature",
                    MetricFormat.temp(tempValue), "°C",
                    bar(tempValue, "amber") + cap
                )
            )
        }

        metrics.networkDownBps?.let { down ->
            val (value, unit) = MetricFormat.rateParts(down)
            val cap = metrics.networkUpBps?.let {
                caption("↑ ${MetricFormat.rate(it)} upload · whole phone")
            } ?: caption("Whole phone")
            cards.append(
                metricCard(
                    ICON_NET, "Network",
                    value, unit,
                    sparkline(metrics.networkDownSeries, "var(--emerald)") + cap
                )
            )
        }

        metrics.batteryPercent?.let { percent ->
            val cap = when (metrics.batteryCharging) {
                true -> caption("Charging")
                false -> caption("On battery")
                null -> ""
            }
            cards.append(
                metricCard(
                    ICON_BATTERY, "Battery",
                    percent.toString(), "%",
                    bar(percent.toDouble(), "green") + cap
                )
            )
        }

        val memoryUsed = metrics.memoryUsedBytes
        val memoryTotal = metrics.memoryTotalBytes
        if (memoryUsed != null && memoryTotal != null) {
            MetricFormat.percent(memoryUsed, memoryTotal)?.let { pct ->
                cards.append(
                    metricCard(
                        ICON_MEMORY, "Memory in use",
                        MetricFormat.gb(memoryUsed),
                        "/ ${MetricFormat.gb(memoryTotal)} GB",
                        bar(pct, "") +
                            caption("${MetricFormat.oneDecimal(pct)}% in use")
                    )
                )
            }
        }

        val storageUsed = metrics.storageUsedBytes
        val storageTotal = metrics.storageTotalBytes
        if (storageUsed != null && storageTotal != null) {
            MetricFormat.percent(storageUsed, storageTotal)?.let { pct ->
                cards.append(
                    metricCard(
                        ICON_STORAGE, "Storage in use",
                        MetricFormat.gb(storageUsed),
                        "/ ${MetricFormat.gb(storageTotal)} GB",
                        bar(pct, "") +
                            caption("${MetricFormat.oneDecimal(pct)}% in use")
                    )
                )
            }
        }

        if (cards.isEmpty()) return ""
        return """<div class="metrics">""" + cards.toString() + "</div>"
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

    /** The Overview: the device line under the title, the
     * hero status card, the metric cards for the readings
     * the phone actually carries, and the store counts as
     * the services cards. */
    fun home(status: HostStatus, metrics: DeviceMetrics, theme: String): String {
        fun numCard(label: String, value: Int): String =
            """<div class="card"><div class="label">${Html.esc(label)}</div><div class="num">$value</div></div>"""

        val lineParts = mutableListOf<String>()
        lineParts += Html.esc(metrics.model ?: status.deviceId)
        metrics.androidRelease?.let { lineParts += "Android " + Html.esc(it) }
        metrics.uptimeMs?.let {
            lineParts += "up " + MetricFormat.uptimeShort(it)
        }
        val upPart = metrics.uptimeMs?.let {
            " · up " + MetricFormat.uptimeShort(it)
        } ?: ""

        val body = """<h1>Overview</h1>
<p class="sub">${lineParts.joinToString(" · ")}</p>
<section class="hero">
<div class="hero-top"><span class="dot"></span><span class="hero-title">Your server is online</span></div>
<p class="hero-sub">${status.deploymentsRunning} of ${status.deploymentsTotal} services running$upPart</p>
<a class="hero-link" href="/deployments">Manage services $ICON_ARROW</a>
</section>
${metricCards(metrics)}
<h2 class="section">Services</h2>
<div class="cards">
${numCard("Deployments running", status.deploymentsRunning)}
${numCard("Deployments total", status.deploymentsTotal)}
${numCard("Jobs recorded", status.jobsTotal)}
${numCard("Add ons installed", status.addonsTotal)}
${numCard("Spec version", status.specVersion.toInt())}
<div class="card"><div class="label">Device</div><div class="val">${Html.esc(status.deviceId)}</div></div>
</div>
<p class="note">Every value on this page is read live from the phone itself: the counts from its own stores, the device figures from its own counters and sensors.</p>"""
        return shell("Overview", theme, "home", authed = true, body = body)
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
        sb.append("""<p class="sub">The newest lines each deployment has written, and the feature action log.</p>""")
        sb.append("\n")
        if (blocks.isEmpty()) {
            sb.append("""<div class="empty">No deployment has written a log yet.</div>""")
        } else {
            for (block in blocks) {
                sb.append("""<div class="log-block"><h3>""")
                    .append(Html.esc(block.name)).append("</h3>\n")
                sb.append("<pre>").append(Html.esc(block.lines.joinToString("\n")))
                    .append("</pre></div>\n")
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
