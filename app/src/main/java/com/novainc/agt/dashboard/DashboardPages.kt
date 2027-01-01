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
 * sidebar is a fixed column on wide screens; under the
 * phone breakpoint the sidebar layout becomes a top bar
 * with a CSS only drawer (a hidden checkbox, a label menu
 * button and a label scrim, no JavaScript) that slides the
 * same grouped nav in from the left, while the topbar
 * layout keeps its stacked mobile shape. The content
 * column caps at 1060px, the cards flow in auto fitting
 * grids, and the deployments table scrolls sideways
 * inside its own wrapper rather than breaking the page.
 * A CSS only motion layer (page rise, staggered cards,
 * a pulsing hero dot, growing bars, drawing sparklines,
 * hover and press states) sits in the same stylesheet
 * and is switched off whole under prefers-reduced-motion.
 */
object DashboardPages {
    fun vault(theme: String, layout: String, csrf: String = "", entries: List<Pair<String,String>> = emptyList()): String {
        val body = "<section class=\"card\"><h2>Vault</h2><p>Secrets per agent. Names only shown. Values never shown back. Add secret by name and value, agents use it in deployments and Alpine browser login.</p><form method=\"post\" action=\"/vault\"><input type=\"hidden\" name=\"csrf\" value=\"$csrf\"><label>Agent</label><select name=\"agent\" required style=\"width:100%;padding:16px;border-radius:14px;font-size:16px\"><option value=\"\">Select agent</option><option>phoenix</option><option>little_phoenix</option><option>archer</option></select><label>Secret name</label><input name=\"name\" required style=\"width:100%;padding:16px;border-radius:14px;font-size:16px;box-sizing:border-box\"><label>Secret value<input name=\"value\" type=\"password\" required></label><button class=\"primary\" type=\"submit\">Save secret</button></form><h3>Stored secrets</h3>"+entries.joinToString("") { (a,n) -> "<div style=\"display:flex;justify-content:space-between;padding:12px;border:1px solid var(--border);border-radius:12px;margin:8px 0\"><span><b>"+a+"</b> "+n+"</span><form method=\"post\" action=\"/vault\"><input type=\"hidden\" name=\"csrf\" value=\"$csrf\"><input type=\"hidden\" name=\"agent\" value=\""+a+"\"><input type=\"hidden\" name=\"name\" value=\""+n+"\"><input type=\"hidden\" name=\"action\" value=\"delete\"><button type=\"submit\">Delete</button></form></div>" }+"</section>"
        return shell("Vault", theme, "vault", true, body, layout = layout, csrf = csrf)
    }


    // ---- shared shell ----

    private fun icon(paths: String): String =
        """<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">$paths</svg>"""

    private val ICON_GRID = icon(
        """<rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/>"""
    )
    private val ICON_LAYERS = icon(
        """<path d="M12 3l9 5-9 5-9-5 9-5z"/><path d="M3 13l9 5 9-5"/>"""
    )

    /** The dashboard site icon: the same layers mark the
     * brand carries in the page, gold on the matte black
     * tile, served as SVG at both icon paths so the tab
     * shows the AGT mark before sign in and after. */
    val FAVICON_SVG: String =
        """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="14" fill="#0A0A0B"/><g transform="translate(10 12) scale(1.833)" fill="none" stroke="#D9A62E" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3l9 5-9 5-9-5 9-5z"/><path d="M3 13l9 5 9-5"/></g></svg>"""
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
    private val ICON_MENU = icon(
        """<path d="M4 7h16M4 12h16M4 17h16"/>"""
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
    private val ICON_BOX = icon(
        """<path d="M12 3l8 4.5v9L12 21l-8-4.5v-9z"/><path d="M12 12l8-4.5M12 12v9M12 12L4 7.5"/>"""
    )
    private val ICON_SEARCH = icon(
        """<circle cx="11" cy="11" r="7"/><path d="M20 20l-3.8-3.8"/>"""
    )
    private val ICON_USERS = icon(
        """<circle cx="9" cy="8" r="3.5"/><path d="M3 20c0-3.3 2.7-5.5 6-5.5s6 2.2 6 5.5"/><path d="M16 5.2a3.5 3.5 0 0 1 0 5.9M18.5 14.9c1.5.9 2.5 2.6 2.5 5.1"/>"""
    )
    private val ICON_DOWNLOAD = icon(
        """<path d="M12 3v11"/><path d="M7 10l5 5 5-5"/><path d="M3 19h18"/>"""
    )
    private val ICON_REFRESH = icon(
        """<path d="M20 12a8 8 0 1 1-2.3-5.6"/><path d="M20 3v4h-4"/>"""
    )
    private val ICON_GAUGE = icon(
        """<path d="M4 15a8 8 0 1 1 16 0"/><path d="M12 15l4.2-4.2"/><path d="M2 20h20"/>"""
    )
    private val ICON_SPARK = icon(
        """<path d="M12 3l1.9 5.6L19.5 10l-5.6 1.9L12 17.5l-1.9-5.6L4.5 10l5.6-1.4z"/><path d="M19 16.5l.8 2.2 2.2.8-2.2.8-.8 2.2-.8-2.2-2.2-.8 2.2-.8z"/>"""
    )
    private val ICON_PADS = icon(
        """<circle cx="5" cy="5" r="0.8"/><circle cx="12" cy="5" r="0.8"/><circle cx="19" cy="5" r="0.8"/><circle cx="5" cy="12" r="0.8"/><circle cx="12" cy="12" r="0.8"/><circle cx="19" cy="12" r="0.8"/><circle cx="5" cy="19" r="0.8"/><circle cx="12" cy="19" r="0.8"/><circle cx="19" cy="19" r="0.8"/>"""
    )
    private val ICON_PC = icon(
        """<rect x="3" y="4" width="18" height="12" rx="2"/><path d="M9 20h6M12 16v4"/>"""
    )
    private val ICON_SLIDERS = icon(
        """<path d="M3 7h9M18 7h3M3 17h3M12 17h9"/><circle cx="15" cy="7" r="2.2"/><circle cx="9" cy="17" r="2.2"/>"""
    )

    private const val CSS = """
:root{--bg:#050508;--surface:#0d0d12;--gold:#FFE600;--gold-soft:#FF6EC7;--emerald:#8DFF7A;--amber:#FFE600;--danger:#FF2A2A;--text:#FFFFFF;--dim:#C9C9D1;--border:#FF6EC7;--pre:#050508;--accent:#111111}
[data-theme="light"]{--bg:#FFFFFF;--surface:#FFFFFF;--gold:#111111;--gold-soft:#FF6EC7;--emerald:#2FA84F;--amber:#B58900;--danger:#FF2A2A;--text:#111111;--dim:#555555;--border:#111111;--pre:#FFF8DC;--accent:#FFE600}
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
.spark{width:100%;height:64px;display:block;margin-top:12px}
.track{height:10px;border-radius:99px;background:var(--bg);border:1px solid var(--border);margin-top:12px;overflow:hidden}
.fill{height:100%;background:var(--gold);width:var(--w,0%)}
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
.console{position:relative;background:#050506;border:1px solid var(--border);border-radius:14px;overflow:hidden}
.console-out{margin:0;border:none;border-radius:0;background:#050506;color:#E8E4D8;height:46vh;min-height:260px;overflow-y:auto;padding:14px 16px;font-size:13.5px;cursor:text}
.console-bar{display:flex;align-items:center;gap:10px;padding:10px 14px;border-top:1px solid var(--border);background:var(--surface)}
.console-state{font-size:13.5px;color:var(--dim);display:flex;align-items:center;gap:8px}
.console-state .cdot{width:9px;height:9px;border-radius:50%;background:var(--danger);flex:0 0 9px}
.console-state.on .cdot{background:var(--emerald)}
.console-keys{position:absolute;left:10px;bottom:10px;width:16px;height:16px;opacity:0;border:none;padding:0;margin:0;background:transparent;color:transparent;font-size:16px;pointer-events:none}
.console-cursor{background:var(--gold-soft);color:#050506;animation:consoleblink 1.1s steps(1) infinite}
@keyframes consoleblink{0%,55%{opacity:1}56%,100%{opacity:0}}
.term-form{display:flex;gap:8px;margin-top:4px}
.term-form input[type=text]{flex:1;min-width:0;padding:12px;border-radius:10px;border:1px solid var(--border);background:var(--surface);color:var(--text);font-size:15px;font-family:ui-monospace,Menlo,Consolas,monospace}
.term-form button.primary{color:#111!important;background:#FFE600!important;width:auto;margin-top:0;padding:12px 22px}
button.primary{color:#111!important;background:#FFE600!important;width:100%;margin-top:14px;padding:12px;border:none;border-radius:10px;background:var(--gold);color:#0A0A0B;font-size:16px;font-weight:700;cursor:pointer}
.error{color:var(--danger);font-size:14px;margin-top:12px;text-align:left}
.empty{color:var(--dim);background:var(--surface);border:1px solid var(--border);border-radius:12px;padding:16px}
.notice{background:var(--surface);border:1px solid var(--emerald);color:var(--text);border-radius:12px;padding:12px 14px;margin-bottom:16px;font-size:14.5px}
.notice.bad{border-color:var(--danger)}
.inline-form{display:inline-block;margin:2px 2px 2px 0}
.mini-btn{padding:6px 12px;border-radius:8px;border:1px solid var(--border);background:var(--bg);color:var(--text);font-size:13px;font-weight:600;cursor:pointer}
.mini-btn:hover{color:var(--gold-soft);border-color:var(--gold)}
.mini-btn.danger:hover{color:var(--danger);border-color:var(--danger)}
.btn-link{display:inline-flex;align-items:center;gap:8px;padding:11px 18px;border-radius:10px;background:var(--gold);color:#0A0A0B;font-size:15px;font-weight:700;text-decoration:none;margin:0 8px 8px 0}
.btn-link svg{width:17px;height:17px}
.link-text{color:var(--dim);font-size:13.5px;margin:2px 0 14px;word-break:break-all;font-family:ui-monospace,Menlo,Consolas,monospace}
.btn-link.ghost{background:var(--surface);color:var(--gold-soft);border:1px solid var(--border)}
.form-card{background:var(--surface);border:1px solid var(--border);border-radius:14px;padding:18px;margin-bottom:16px}
.form-card h3{margin-top:0}
input[type=text],input[type=url],input[type=search]{width:100%;padding:12px;border-radius:10px;border:1px solid var(--border);background:var(--bg);color:var(--text);font-size:16px;margin-bottom:10px}
.search-form{display:flex;gap:8px;margin-bottom:16px}
.search-form input{flex:1;margin-bottom:0}
.search-form button.primary{color:#111!important;background:#FFE600!important;width:auto;margin-top:0;padding:12px 22px}
.chart{width:100%;height:90px;display:block}
.kv{display:flex;justify-content:space-between;gap:14px;padding:9px 0;border-bottom:1px solid var(--border);font-size:14.5px}
.kv:last-child{border-bottom:none}
.kv .k{color:var(--dim)}
.kv .v{font-weight:600;text-align:right;word-break:break-all}
.stage{display:flex;align-items:center;gap:10px;padding:7px 0;border-bottom:1px solid var(--border);font-size:14px}
.stage:last-child{border-bottom:none}
.stage .sname{flex:1}
.stage .spct{color:var(--dim);font-size:13px}
.dock-face{text-align:left;padding:12px 0}
.dock-device{font-size:21px;color:var(--dim);margin-bottom:6px}
.dock-big{font-size:64px;font-weight:800;line-height:1.05;color:var(--gold-soft)}
.dock-label{font-size:19px;color:var(--dim);text-transform:uppercase;letter-spacing:.07em;margin-top:26px}
.dock-list{list-style:none;margin:10px 0 0;padding:0}
.dock-list li{font-size:30px;font-weight:700;padding:8px 0;border-bottom:1px solid var(--border)}
.dock-list li .badge{font-size:15px;vertical-align:middle;margin-left:10px}
[data-theme="oled"]{--bg:#000000;--surface:#0B0B0D;--border:#232326;--text:#F5F2EA;--dim:#9A97A3;--gold:#D9A62E;--gold-soft:#F2C14E;--emerald:#34D399;--amber:#F5B544;--danger:#E5534B;--pre:#060607}
[data-theme="midnight"]{--bg:#07090F;--surface:#10141F;--border:#232B3D;--text:#EDF0F7;--dim:#98A0B3;--gold:#D9A62E;--gold-soft:#F2C14E;--emerald:#34D399;--amber:#F5B544;--danger:#E5534B;--pre:#0A0D16}
.layout.topbar{flex-direction:column}
.layout.topbar .side{width:100%;position:static;height:auto;border-right:none;border-bottom:1px solid var(--border);padding:10px 18px}
.layout.topbar .brand{padding:2px 6px 8px}
.layout.topbar nav{display:flex;flex-wrap:wrap;gap:2px;margin-top:2px}
.layout.topbar nav a{width:auto}
.layout.topbar .nav-group{width:100%;padding:8px 10px 2px}
.layout.topbar .side-foot{border-top:none;margin-top:6px;padding:8px 6px 2px;display:flex;gap:14px;align-items:center}
.layout.topbar main{padding:22px 20px 48px}
select{width:100%;padding:12px;border-radius:10px;border:1px solid var(--border);background:var(--bg);color:var(--text);font-size:16px;margin-bottom:10px}
.check-row{display:flex;align-items:center;gap:10px;padding:8px 0;font-size:15px}
.check-row input{width:19px;height:19px;accent-color:var(--gold)}
textarea.query{width:100%;min-height:74px;padding:12px;border-radius:10px;border:1px solid var(--border);background:var(--bg);color:var(--text);font-size:14.5px;font-family:ui-monospace,Menlo,Consolas,monospace;margin-bottom:10px}
.pager{display:flex;gap:10px;align-items:center;margin:12px 0}
.page-head{display:flex;align-items:flex-start;justify-content:space-between;gap:14px;flex-wrap:wrap}
.page-head .btn-link{margin:2px 0 0;flex:0 0 auto}
.nav-check{position:absolute;width:1px;height:1px;opacity:0;pointer-events:none}
.mobile-bar{display:none;align-items:center;gap:12px;background:var(--surface);border-bottom:1px solid var(--border);padding:10px 14px;position:sticky;top:0;z-index:50}
.mobile-bar .brand{padding:0}
.mobile-bar .page-title{font-weight:600;font-size:16px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.menu-btn{margin-right:auto;display:inline-flex;align-items:center;gap:8px;background:var(--bg);border:1px solid var(--border);color:var(--text);border-radius:10px;padding:8px 12px;font-size:14px;font-weight:600;cursor:pointer}
.menu-btn svg{width:19px;height:19px;flex:0 0 19px;transition:transform .3s ease}.nav-check:checked ~ .mobile-bar .menu-btn svg{transform:rotate(90deg) scale(1.1)}
.scrim{display:none}
@keyframes rise{from{opacity:0;transform:translateY(10px)}to{opacity:1;transform:translateY(0)}}
@keyframes fillgrow{from{width:0}}
@keyframes drawline{from{stroke-dasharray:420;stroke-dashoffset:420}to{stroke-dasharray:420;stroke-dashoffset:0}}
@keyframes drawchart{from{stroke-dasharray:1000;stroke-dashoffset:1000}to{stroke-dasharray:1000;stroke-dashoffset:0}}
@keyframes ringpulse{from{transform:scale(.55);opacity:.75}to{transform:scale(1.6);opacity:0}}
main>*{animation:rise .38s ease-out backwards}
.metric,.card{animation:rise .45s ease-out backwards}
.metrics>.metric:nth-child(2),.cards>.card:nth-child(2){animation-delay:.05s}
.metrics>.metric:nth-child(3),.cards>.card:nth-child(3){animation-delay:.1s}
.metrics>.metric:nth-child(4),.cards>.card:nth-child(4){animation-delay:.15s}
.metrics>.metric:nth-child(5),.cards>.card:nth-child(5){animation-delay:.2s}
.metrics>.metric:nth-child(6),.cards>.card:nth-child(6){animation-delay:.25s}
.metrics>.metric:nth-child(7){animation-delay:.3s}
.metrics>.metric:nth-child(8){animation-delay:.35s}
.dot{position:relative}
.dot::after{content:"";position:absolute;inset:-4px;border-radius:50%;border:2px solid var(--emerald);opacity:0;animation:ringpulse 2.2s ease-out infinite}
.fill{animation:fillgrow .85s ease-out backwards}
.spark polyline{animation:drawline 1.1s ease-out .1s backwards}
.chart polyline{animation:drawchart 1.2s ease-out .1s backwards}
button.primary{color:#111!important;background:#FFE600!important;border:2px solid transparent;background:linear-gradient(var(--accent),var(--accent)) padding-box,linear-gradient(120deg,#fff8dc,#c9a227,#fff,#8a6d1f,#f5e6a8) border-box;background-size:100% 100%,200% 200%;animation:liquidMetal 3s linear infinite}@keyframes liquidMetal{to{background-position:0 0,200% 0}}button.primary,.btn-link,.mini-btn,.icon-btn,.side-btn,.menu-btn{transition:transform .16s ease,box-shadow .16s ease,color .16s ease,background-color .16s ease,border-color .16s ease}
button.primary:hover,.btn-link:hover{transform:translateY(-1px);box-shadow:0 5px 16px rgba(0,0,0,.35)}
button.primary:active,.btn-link:active{transform:translateY(0)}
.mini-btn:hover,.icon-btn:hover{transform:translateY(-1px)}
.mini-btn:active,.icon-btn:active,.side-btn:active,.menu-btn:active{transform:scale(.97)}
.side nav a{transition:color .15s ease,background-color .15s ease}
td{transition:background-color .15s ease}
tr:hover td{background:var(--bg)}
.badge{transition:color .2s ease,border-color .2s ease,background-color .2s ease}
input,select,textarea{transition:border-color .15s ease,box-shadow .15s ease}
input:focus,select:focus,textarea:focus{border-color:var(--gold);box-shadow:0 0 0 3px rgba(217,166,46,.18);outline:none}
details>*:not(summary){animation:rise .3s ease-out backwards}
.device-page h2{font-size:18px;margin:26px 0 10px}
.device-page .cards{grid-template-columns:repeat(auto-fit,minmax(270px,1fr))}
.device-page .cards>.empty{grid-column:1/-1}
.device-page .card{min-width:0}
.device-page .cards>.card{max-width:640px}
.device-page .card .val{word-break:normal;overflow-wrap:break-word;line-height:1.3}
.device-page .metric-cap{line-height:1.55;overflow-wrap:break-word}
.device-page .bar{height:10px;border-radius:99px;border:1px solid var(--border);margin-top:14px;background:linear-gradient(90deg,var(--gold) var(--w,0%),var(--bg) var(--w,0%))}
.device-page a{color:var(--gold-soft);text-decoration:none;font-weight:600}
.device-page a:hover{color:var(--text)}
.device-page a.mini-btn{color:var(--text);display:inline-flex;align-items:center}
.device-page a.mini-btn:hover{color:var(--gold-soft)}
.device-page .card .mini-btn{margin-top:14px}
.device-page input:not([type=hidden]):not([type=checkbox]):not([type=file]),.device-page select{background:var(--bg);color:var(--text);border:1px solid var(--border);border-radius:9px;padding:8px 11px;font-size:14px;font-family:inherit;box-sizing:border-box}
.device-page input::placeholder{color:var(--dim)}
.device-page input[type=checkbox]{width:18px;height:18px;accent-color:var(--gold);flex:0 0 18px}
.device-page .tool-row{display:flex;flex-wrap:wrap;gap:8px;align-items:center;margin:12px 0}
.device-page .tool-row form,.device-page .search-row{display:flex;flex-wrap:wrap;gap:8px;align-items:center}
.device-page .tool-row input[type=text]{width:300px;max-width:100%;margin-bottom:0}
.device-page .search-row{margin:16px 0 4px}
.device-page .search-row input[type=search]{flex:1;min-width:200px;margin-bottom:0}
.device-page .settings-form{display:flex;flex-wrap:wrap;gap:10px 20px;align-items:center;background:var(--surface);border:1px solid var(--border);border-radius:14px;padding:16px}
.device-page .settings-form label{display:inline-flex;align-items:center;gap:9px;margin:0;font-size:14.5px;color:var(--text)}
.device-page .settings-form input[type=number]{width:84px}
.device-page table{min-width:880px}
.device-page td.num-cell,.device-page td.time-cell{white-space:nowrap}
.device-page td.name-cell{min-width:180px}
.device-page th,.device-page td{padding:10px 14px;vertical-align:middle}
.device-page td{overflow-wrap:break-word}
.device-page .file-link{overflow-wrap:break-word}
.device-page .file-actions{display:flex;flex-wrap:wrap;gap:6px;align-items:center}
.device-page .file-actions form{display:inline-flex;gap:6px;align-items:center;margin:0}
.device-page .file-actions .mini-btn{white-space:nowrap}
.device-page .file-actions select{width:auto;max-width:170px;margin-bottom:0;padding:6px 9px;font-size:13px}
.device-page .file-actions input[type=text]{width:132px;margin-bottom:0;padding:6px 9px;font-size:13px}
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
.layout:not(.topbar) .mobile-bar{display:flex}
.layout:not(.topbar) .side{position:fixed;top:0;left:0;bottom:0;width:min(300px,84vw);height:100vh;height:100dvh;padding:18px 14px;border-right:1px solid var(--border);border-bottom:none;z-index:60;transform:translateX(-106%);transition:transform .34s cubic-bezier(.32,.72,.24,1),box-shadow .34s ease;overflow-y:auto}
.layout:not(.topbar) .nav-check:checked~.side{transform:translateX(0);box-shadow:24px 0 48px rgba(0,0,0,.45)}
.layout:not(.topbar) .scrim{display:block;position:fixed;inset:0;background:rgba(0,0,0,.55);opacity:0;visibility:hidden;transition:opacity .3s ease,visibility 0s linear .3s;z-index:55}
.layout:not(.topbar) .nav-check:checked~.scrim{opacity:1;visibility:visible;transition:opacity .3s ease}
.layout:not(.topbar) .side .brand{padding:2px 8px 12px}
.layout:not(.topbar) .side nav{display:flex;flex-direction:column;gap:2px;grid-template-columns:none}
.layout:not(.topbar) .nav-group{grid-column:auto;padding:15px 10px 5px}
.layout:not(.topbar) .side nav a{flex-direction:row;gap:10px;font-size:15px;padding:9px 10px;justify-content:flex-start;text-align:left}
.layout:not(.topbar) .side-foot{flex-direction:column;flex-wrap:nowrap}
.layout:not(.topbar) .side-foot form{flex:none}
.layout:not(.topbar) .side-btn{justify-content:flex-start}
.device-page .cards{grid-template-columns:1fr}
.device-page .card{padding:18px}
.device-page .card .val{font-size:20px}
.device-page .table-wrap{overflow-x:visible}
.device-page table{min-width:0}
.device-page thead{display:none}
.device-page tr{display:block;padding:10px 0;border-bottom:1px solid var(--border)}
.device-page tr:last-child{border-bottom:none}
.device-page td{display:block;border-bottom:none;padding:3px 16px}
.device-page td:first-child{font-weight:600;font-size:15px;padding-top:6px}
.device-page td.actions-cell{padding-top:9px;padding-bottom:8px}
.device-page .tool-row form{flex:1 1 100%}
.device-page .tool-row input[type=text]{flex:1;min-width:0}
.device-page .settings-form label{flex:1 1 100%}
}

.device-page .pc-spread{display:flex;align-items:flex-start;justify-content:space-between;gap:14px;flex-wrap:wrap}
.device-page .pc-spread>div{flex:1;min-width:260px}
.device-page .pc-spread .sub{max-width:760px}
.device-page .pc-pill{display:inline-flex;align-items:center;gap:8px;border:1px solid var(--border);border-radius:999px;padding:5px 13px;font-size:13px;color:var(--text);background:var(--surface);white-space:nowrap;margin-top:4px}
.device-page .pc-dot{width:9px;height:9px;border-radius:50%;background:var(--emerald);box-shadow:0 0 10px rgba(52,211,153,.55);flex:0 0 9px}
.device-page .pc-dot.amber{background:var(--amber);box-shadow:0 0 10px rgba(245,181,68,.55)}
.device-page .pc-tabs{display:flex;flex-wrap:wrap;gap:6px;margin:0 0 18px}
.device-page .pc-tabs a{padding:7px 13px;border-radius:999px;border:1px solid var(--border);color:var(--dim);font-size:13.5px;font-weight:600}
.device-page .pc-tabs a.on{color:var(--gold-soft);border-color:var(--gold);background:var(--surface)}
.device-page .pc-grid{display:grid;grid-template-columns:1fr 1fr;gap:18px;margin-bottom:18px}
.device-page .pc-grid3{display:grid;grid-template-columns:1fr 1fr 1fr;gap:18px;margin-bottom:18px}
.device-page .pc-grid .card,.device-page .pc-grid3 .card{max-width:none}
.device-page .pc-wide{margin-bottom:18px;max-width:none}
.device-page .pc-card-title{font-size:19px;font-weight:750;margin:4px 0 8px}
.device-page .pc-card-text{color:var(--dim);font-size:14.5px;line-height:1.55;margin:0 0 10px}
.device-page .pc-sec{font-size:19px;font-weight:750;margin:26px 0 14px}
.device-page .pc-ico{width:40px;height:40px;border-radius:11px;background:var(--bg);border:1px solid var(--border);display:flex;align-items:center;justify-content:center;color:var(--gold-soft)}
.device-page .pc-kv-gap{margin-top:10px}
.device-page .pc-term{background:var(--pre);border:1px solid var(--border);border-radius:13px;padding:16px 18px;font-family:ui-monospace,Menlo,Consolas,monospace;font-size:13.5px;line-height:1.7;white-space:pre-wrap;word-break:break-word;margin:10px 0}
.device-page .pc-term b{color:var(--gold-soft);font-weight:600}
.device-page .pc-green{color:var(--emerald)}
.device-page .pc-form{display:block;margin-top:12px}
.device-page .pc-form label{display:block;margin-bottom:10px}
.device-page .pc-form input[type=text],.device-page .pc-form input[type=number],.device-page .pc-form textarea{width:100%;margin-top:5px}
.device-page .pc-code-input{font-size:24px;letter-spacing:.22em;text-align:center;font-weight:800;color:var(--gold-soft)}
.device-page .pc-inline{display:inline-flex;flex-wrap:wrap;gap:8px;align-items:center}
.device-page .pc-screen{width:100%;height:auto;max-height:78vh;object-fit:contain;background:#000;border:1px solid var(--border);border-radius:13px;display:block;margin:0;touch-action:none;cursor:crosshair;user-select:none;-webkit-user-select:none;-webkit-touch-callout:none}
.device-page .pc-screen-wrap{position:relative;margin:10px 0}
.device-page .pc-cursor{position:absolute;width:25px;height:30px;transform:translate(-4px,-3px);pointer-events:none;z-index:3;filter:drop-shadow(1px 2px 2px rgba(0,0,0,.55))}.device-page .pc-cursor svg{display:block;width:100%;height:100%;overflow:visible}
.device-page .pc-mode{display:flex;flex-wrap:wrap;gap:8px;margin-top:10px;align-items:center}
.device-page .pc-mode-btn[aria-pressed="true"]{color:var(--gold-soft);border-color:var(--gold);background:rgba(217,166,46,.12)}
.device-page .pc-keys-bar .pc-form{display:flex;flex-wrap:nowrap;gap:8px;align-items:end;margin-top:0;width:100%}
.device-page .pc-keys-bar label{flex:1 1 260px;margin-bottom:0}
.device-page .pc-keys-bar input[type=text]{width:100%}
.device-page .pc-live-state{margin-left:auto;color:var(--emerald);border:1px solid rgba(52,211,153,.45);border-radius:999px;padding:6px 12px;font-size:12px;font-weight:800;letter-spacing:.08em;text-transform:uppercase}
.device-page .pc-typing-label{width:100%}
.device-page .pc-keys-bar input[type=text]{min-height:56px;font-size:17px;border-radius:13px;padding:14px 16px}
.device-page .pc-special-keys{display:flex;flex-wrap:wrap;gap:7px;margin-top:13px}
.device-page .pc-special-key{min-width:52px;min-height:44px;flex:1 1 52px;border:1px solid #34343A;border-bottom-color:#050506;border-radius:10px;background:linear-gradient(180deg,#242428,#17171A);color:var(--text);box-shadow:0 3px 0 #050506,inset 0 1px 0 rgba(255,255,255,.08);font:inherit;font-size:13px;font-weight:750;padding:8px 10px;cursor:pointer;touch-action:none;user-select:none;-webkit-user-select:none;-webkit-touch-callout:none}
.device-page .pc-special-key:active,.device-page .pc-special-key.pc-key-down{transform:translateY(2px);box-shadow:0 1px 0 #050506;border-color:var(--gold)}
.device-page .pc-special-key[aria-pressed="true"]{color:#0A0A0B;background:linear-gradient(180deg,var(--gold-soft),var(--gold));border-color:var(--gold-soft)}
@media (max-width:760px){.device-page .pc-special-key{min-width:44px;flex-basis:44px;min-height:46px;font-size:12px;padding:7px 5px}.device-page .pc-live-state{margin-left:0}}
.device-page .pc-steps .pc-step{display:flex;gap:16px;padding:16px 4px;border-bottom:1px solid var(--border)}
.device-page .pc-steps .pc-step:last-child{border-bottom:none}
.device-page .pc-mark{width:34px;height:34px;flex:0 0 34px;border-radius:50%;display:flex;align-items:center;justify-content:center;border:1px solid var(--border);color:var(--dim);background:var(--bg);font-weight:750;font-size:14px}
.device-page .pc-mark.done{background:rgba(52,211,153,.14);border-color:var(--emerald);color:var(--emerald)}
.device-page .pc-mark.now{border-color:var(--gold);color:var(--gold-soft)}
.device-page .pc-mark.failed{border-color:var(--danger);color:var(--danger)}
.device-page .pc-step-body{flex:1;min-width:0}
.device-page .pc-step-title{font-weight:750;font-size:16px;margin-bottom:4px}
.device-page .pc-tag{font-size:12px;font-weight:750;letter-spacing:.08em;padding:4px 11px;border-radius:999px;border:1px solid var(--border);color:var(--dim);white-space:nowrap}
.device-page .pc-tag.ok{color:var(--emerald);border-color:var(--emerald)}
.device-page .pc-tag.now{color:var(--gold-soft);border-color:var(--gold)}
.device-page .pc-tag.warn{color:var(--amber);border-color:var(--amber)}
.device-page .pc-list{padding:6px 22px}
.device-page .pc-row{display:flex;gap:16px;align-items:flex-start;padding:18px 0;border-bottom:1px solid var(--border)}
.device-page .pc-row:last-child{border-bottom:none}
.device-page .pc-row-body{flex:1;min-width:0}
.device-page .pc-row-title{font-weight:750;font-size:16px;margin-bottom:3px}
.device-page .pc-row .pc-card-text{margin:0}
.device-page .pc-row-tag{padding-top:2px}
.device-page .pc-actions{display:flex;flex-wrap:wrap;gap:8px;align-items:center;margin-top:12px}
.device-page .pc-actions .pc-form{margin-top:0}
.device-page .pc-rename{margin-top:10px}
.device-page .pc-rename summary{color:var(--dim);font-size:13px;font-weight:600;cursor:pointer}
.device-page .pc-power-btn{padding:11px 20px;font-size:15px;border-radius:11px}
.device-page .mini-btn.danger{color:var(--danger);border-color:rgba(229,83,75,.55)}
.device-page .pc-chain{margin:0;font-size:15px;color:var(--text)}
.device-page .pc-approval{border-color:var(--gold)}
.device-page .pc-dim{opacity:.42}
.device-page .pc-revoke{max-width:680px;margin:-8px auto 22px;background:var(--surface);border:1px solid rgba(217,166,46,.45);border-radius:20px;padding:30px 34px;box-shadow:0 24px 60px rgba(0,0,0,.55)}
.device-page .pc-revoke-title{font-size:27px;font-weight:800;margin:6px 0 12px}
.device-page .pc-revoke-rows{background:var(--bg);border:1px solid var(--border);border-radius:14px;padding:8px 18px;margin:16px 0}
.device-page .pc-revoke .pc-form{display:flex;flex-wrap:wrap;gap:10px;align-items:center}
@media (max-width:760px){
.device-page .pc-row{flex-wrap:wrap}
.device-page .pc-row-body{flex:1 1 calc(100% - 64px)}
.device-page .pc-row-tag{flex:1 1 100%;margin-left:56px}
.device-page .pc-revoke{padding:24px 20px}
.device-page .kv{gap:14px}
.device-page .kv .v{max-width:64%;overflow-wrap:normal;word-break:normal}
}
.device-page .pc-revoke .label{text-transform:uppercase;letter-spacing:.14em;color:var(--dim);font-size:12px;font-weight:750}
@media (max-width:760px){
.device-page .pc-grid,.device-page .pc-grid3{grid-template-columns:1fr}
.device-page .pc-screen{max-height:62vh}
.device-page .pc-step-tag{display:none}
}
.space-bar{display:flex;align-items:center;gap:12px;flex-wrap:wrap;background:var(--surface);border:1px solid var(--border);border-radius:14px;padding:10px 12px;margin-bottom:18px}
.space-bar-label{color:var(--dim);font-size:12px;font-weight:750;letter-spacing:.08em;text-transform:uppercase;white-space:nowrap}
.space-chips{display:flex;flex-wrap:wrap;gap:8px;align-items:center}
.space-chip{display:inline-flex;align-items:center;gap:8px;padding:8px 13px;border-radius:999px;border:1px solid var(--border);color:var(--dim);text-decoration:none;font-size:14px;font-weight:650;background:var(--bg)}
.space-chip:hover{color:var(--text);border-color:var(--gold)}
.space-chip.on{color:var(--gold-soft);border-color:var(--gold);background:var(--surface)}
.space-chip.add{border-style:dashed}
.space-chip-kind{color:var(--dim);font-size:12px;font-weight:600}
.space-dot{width:9px;height:9px;border-radius:50%;background:var(--emerald);box-shadow:0 0 10px rgba(52,211,153,.55);flex:0 0 9px}
.space-dot.dim{background:var(--amber);box-shadow:0 0 10px rgba(245,181,68,.55)}
.space-card-head{display:flex;align-items:flex-start;justify-content:space-between;gap:10px;flex-wrap:wrap}
@media (max-width:760px){.space-bar{align-items:flex-start;flex-direction:column;gap:8px}.space-chip{padding:9px 12px}}
@media (prefers-reduced-motion:reduce){
*,*::before,*::after{animation-duration:.01ms!important;animation-delay:0s!important;animation-iteration-count:1!important;transition-duration:.01ms!important;transition-delay:0s!important;scroll-behavior:auto!important}
}
"""

    /** The web app script (dashboard web app build): the
     * one script every signed in page carries. It turns the
     * server rendered pages into one live shell: nav clicks
     * and page form posts are fetched as fragments and the
     * main region swaps in place, with history kept, so a
     * section switch never loads a whole page. Without the
     * script every link and form still works the plain way,
     * page by page, exactly as the dashboard always did.
     * On the Overview it polls the metrics endpoint and
     * repaints the cards; on the Terminal it wires the
     * console: the console surface itself is the input, the
     * line being typed renders inside it at the prompt with
     * a block cursor, finished lines ride the input
     * endpoint, and output streams back through the long
     * poll endpoint. Written
     * without any library and without template literals, so
     * it can ride inside this raw string untouched. */
    private const val APP_JS = """
(function(){
function qs(s,r){return (r||document).querySelector(s);}
function qsa(s,r){return Array.prototype.slice.call((r||document).querySelectorAll(s));}
function csrf(){var m=qs('meta[name="agt-csrf"]');return m?m.getAttribute('content'):'';}
function fragFetch(url,opts){opts=opts||{};var h={};if(opts.headers){for(var k in opts.headers){h[k]=opts.headers[k];}}h['X-Agt-Frag']='1';opts.headers=h;opts.credentials='same-origin';return fetch(url,opts);}
var navSeq=0;
function setActive(path){qsa('.side nav a').forEach(function(a){if(a.getAttribute('href')===path){a.classList.add('active');}else{a.classList.remove('active');}});}
function swapMain(html,title,path){var main=qs('main');if(!main){window.location.href=path;return;}main.innerHTML=html;if(title){document.title=title+' · AGT Dashboard';var t=qs('.page-title');if(t){t.textContent=title;}}if(path){setActive(path);}var c=qs('#nav-toggle');if(c){c.checked=false;}window.scrollTo(0,0);initPage();}
function handleFrag(x,path,push){if(x.text.indexOf('<!DOCTYPE')===0){window.location.href=x.res.url||path;return;}swapMain(x.text,x.res.headers.get('X-Agt-Title'),path);if(push){history.pushState({p:path},'',path);}}
function loadPage(path,push){var seq=++navSeq;fragFetch(path).then(function(res){return res.text().then(function(text){return {res:res,text:text};});}).then(function(x){if(seq!==navSeq){return;}handleFrag(x,path,push);}).catch(function(){window.location.href=path;});}
document.addEventListener('click',function(e){var t=e.target;var a=t&&t.closest?t.closest('a'):null;if(!a){return;}var href=a.getAttribute('href');if(!href||href.charAt(0)!=='/'||href.indexOf('//')===0||a.target){return;}e.preventDefault();if(href!==window.location.pathname){loadPage(href,true);}});
document.addEventListener('submit',function(e){var f=e.target;var main=qs('main');if(!main||!main.contains(f)){return;}e.preventDefault();var data=new URLSearchParams();new FormData(f).forEach(function(v,k){data.append(k,v);});var action=f.getAttribute('action')||window.location.pathname;var seq=++navSeq;fragFetch(action,{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:data.toString()}).then(function(res){return res.text().then(function(text){return {res:res,text:text};});}).then(function(x){if(seq!==navSeq){return;}handleFrag(x,window.location.pathname,false);}).catch(function(){f.submit();});});
window.addEventListener('popstate',function(){loadPage(window.location.pathname,false);});
function fmt1(v){return (Math.round(v*10)/10).toFixed(1);}
function gb(b){return fmt1(b/1073741824);}
function rateParts(bps){if(bps>=1048576){return [fmt1(bps/1048576),'MB/s'];}if(bps>=1024){return [fmt1(bps/1024),'KB/s'];}return [String(bps),'B/s'];}
function rate(bps){var p=rateParts(bps);return p[0]+' '+p[1];}
function uptime(ms){var m=Math.floor(ms/60000);var d=Math.floor(m/1440);var h=Math.floor((m%1440)/60);var mm=m%60;if(d>0){return d+' d '+h+' h';}if(h>0){return h+' h '+mm+' m';}return mm+' m';}
function sparkPoints(vals){if(!vals||vals.length<2){return '';}var min=Math.min.apply(null,vals);var max=Math.max.apply(null,vals);var span=max-min;var out=[];for(var i=0;i<vals.length;i++){var x=2+(96/(vals.length-1))*i;var f=span>0?(vals[i]-min)/span:0.5;var y=3+50*(1-f);out.push(x.toFixed(1)+','+y.toFixed(1));}return out.join(' ');}
function sparkArea(pts){if(!pts){return '';}var a=pts.split(' ');return a[0].split(',')[0]+',56 '+pts+' '+a[a.length-1].split(',')[0]+',56';}function sparkGrid(){return '<line x1="0" y1="14" x2="100" y2="14" stroke="var(--border)" stroke-width="0.6"/><line x1="0" y1="28" x2="100" y2="28" stroke="var(--border)" stroke-width="0.6"/><line x1="0" y1="42" x2="100" y2="42" stroke="var(--border)" stroke-width="0.6"/><line x1="0" y1="55.4" x2="100" y2="55.4" stroke="var(--border)" stroke-width="0.8"/>';}function setVal(key,val,unit){var el=document.getElementById('mv-'+key);if(!el){return;}el.innerHTML='';el.appendChild(document.createTextNode(val));var u=document.createElement('span');u.className='unit';u.textContent=unit;el.appendChild(u);}
function setBar(key,pct){var el=document.getElementById('mb-'+key);if(el&&pct!==null&&pct!==undefined){el.style.setProperty('--w',Math.max(0,Math.min(100,Math.round(pct)))+'%');}}
function ensureSvg(id,key){var svg=document.getElementById(id);if(svg){return svg;}var card=qs('[data-metric="'+key+'"]');if(!card){return null;}svg=document.createElement('svg');svg.setAttribute('class','spark');svg.setAttribute('id',id);svg.setAttribute('viewBox','0 0 100 56');svg.setAttribute('preserveAspectRatio','none');var cap=document.getElementById('mc-'+key);if(cap){card.insertBefore(svg,cap);}else{card.appendChild(svg);}return svg;}
function setCap(key,text){var el=document.getElementById('mc-'+key);if(el){el.textContent=text;}}
function paintOverview(d){var hero=document.getElementById('ov-hero-sub');if(!hero){return;}hero.textContent=d.running+' of '+d.total+' services running'+(d.uptimeMs!==null?' · up '+uptime(d.uptimeMs):'');var line=document.getElementById('ov-line');if(line){var parts=[];parts.push(d.model||d.deviceId);if(d.android){parts.push('Android '+d.android);}if(d.uptimeMs!==null){parts.push('up '+uptime(d.uptimeMs));}line.textContent=parts.join(' · ');}
if(d.cpuPercent!==null||(d.cpuSeries&&d.cpuSeries.length>1)){if(d.cpuPercent!==null){setVal('cpu',fmt1(d.cpuPercent),'%');}var svg=ensureSvg('ms-cpu','cpu');if(svg){var pts=sparkPoints(d.cpuSeries);svg.innerHTML=pts?sparkGrid()+'<polygon points="'+sparkArea(pts)+'" fill="var(--gold)" fill-opacity="0.16"/><polyline points="'+pts+'" fill="none" stroke="var(--gold)" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>':sparkGrid();}if(d.cpuCores!==null){setCap('cpu','AGT app, '+d.cpuCores+' cores');}}
var temp=d.cpuTempC!==null?d.cpuTempC:d.batteryTempC;if(temp!==null){setVal('temperature',fmt1(temp),'°C');setBar('temperature',temp);if(d.cpuTempC!==null&&d.batteryTempC!==null){setCap('temperature','CPU, battery '+fmt1(d.batteryTempC)+' °C');}}
if(d.downBps!==null||(d.downSeries&&d.downSeries.length>1)){if(d.downBps!==null){var p=rateParts(d.downBps);setVal('network',p[0],p[1]);}var nsvg=ensureSvg('ms-network','network');if(nsvg){var s=sparkGrid();var dp=sparkPoints(d.downSeries);var up=sparkPoints(d.upSeries);if(dp){s+='<polygon points="'+sparkArea(dp)+'" fill="var(--emerald)" fill-opacity="0.14"/><polyline points="'+dp+'" fill="none" stroke="var(--emerald)" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>';}if(up){s+='<polyline points="'+up+'" fill="none" stroke="var(--gold)" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>';}nsvg.innerHTML=s;}if(d.upBps!==null){setCap('network','Upload '+rate(d.upBps)+' · whole phone');}}
if(d.batteryPercent!==null){setVal('battery',String(d.batteryPercent),'%');setBar('battery',d.batteryPercent);if(d.batteryCharging!==null){setCap('battery',d.batteryCharging?'Charging':'On battery');}}
if(d.memoryUsed!==null&&d.memoryTotal!==null){setVal('memory',gb(d.memoryUsed),'/ '+gb(d.memoryTotal)+' GB');setBar('memory',d.memoryPercent);if(d.memoryFree!==null){setCap('memory',gb(d.memoryFree)+' GB free');}}
if(d.storageUsed!==null&&d.storageTotal!==null){setVal('storage',gb(d.storageUsed),'/ '+gb(d.storageTotal)+' GB');setBar('storage',d.storagePercent);if(d.storageFree!==null){setCap('storage',gb(d.storageFree)+' GB free');}}
if(d.connections){d.connections.forEach(function(c){var card=qs('[data-conn="'+c.name+'"]');if(!card){return;}var badge=card.querySelector('.badge');if(badge){badge.textContent=c.state||'unknown';}var cap=card.querySelector('.metric-cap');if(cap){cap.textContent=c.detail;}});}}
var ovTimer=null;
function pollOverview(){if(document.hidden||!document.getElementById('ov-hero-sub')){return;}fetch('/api/overview',{credentials:'same-origin'}).then(function(r){return r.json();}).then(paintOverview).catch(function(){});}
var term=null;
function termEls(){return {out:document.getElementById('term-out'),text:document.getElementById('term-text'),line:document.getElementById('term-line'),input:document.getElementById('term-input'),state:document.getElementById('term-state'),label:document.getElementById('term-state-label'),connect:document.getElementById('term-connect'),disconnect:document.getElementById('term-disconnect')};}
function termSetState(running,label){var e=termEls();if(e.out){e.out.setAttribute('data-running',running?'1':'0');}if(!running&&term){term.rows=0;term.cols=0;}if(e.state){e.state.className='console-state'+(running?' on':'');}if(e.label){e.label.textContent=label||(running?'Connected to the phone shell':'Not connected');}if(e.connect){e.connect.style.display=running?'none':'';}if(e.disconnect){e.disconnect.style.display=running?'':'none';}if(e.input){e.input.disabled=!running;if(!running){e.input.value='';}}termRenderLine();}
function termScroll(){var e=termEls();if(e.out){e.out.scrollTop=e.out.scrollHeight;}}
function termRenderLine(){var e=termEls();if(!e.line){return;}e.line.textContent='';if(!e.input||e.input.disabled){return;}var v=e.input.value;var pos=e.input.selectionStart;if(pos===null||pos===undefined||pos>v.length){pos=v.length;}if(pos>0){e.line.appendChild(document.createTextNode(v.substring(0,pos)));}var cur=document.createElement('span');cur.className='console-cursor';cur.textContent=pos<v.length?v.charAt(pos):' ';e.line.appendChild(cur);if(pos+1<v.length){e.line.appendChild(document.createTextNode(v.substring(pos+1)));}termScroll();}
function termPoll(){if(!term){return;}var my=term;if(document.hidden){setTimeout(termPoll,60000);return;}fetch('/api/terminal/poll?since='+my.offset+'&wait=4000',{credentials:'same-origin'}).then(function(r){return r.json();}).then(function(d){if(term!==my){return;}var e=termEls();if(!e.text){term=null;return;}if(d.resync){e.text.textContent=d.text;}else if(d.text){e.text.textContent=e.text.textContent+d.text;}my.offset=d.next;termSetState(d.running);termScroll();if(d.running){termPoll();}}).catch(function(){if(term===my){setTimeout(termPoll,1500);}});}
function termResize(){var e=termEls();if(!e.out||e.out.getAttribute('data-running')!=='1'){return;}var cols=Math.max(20,Math.min(1000,Math.floor(e.out.clientWidth/8)));var rows=Math.max(5,Math.min(500,Math.floor(e.out.clientHeight/18)));if(term&&term.rows===rows&&term.cols===cols){return;}if(term){term.rows=rows;term.cols=cols;}var body=new URLSearchParams();body.append('csrf',csrf());body.append('rows',String(rows));body.append('cols',String(cols));fetch('/api/terminal/resize',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:body.toString()}).catch(function(){});}
function termSend(text){var body=new URLSearchParams();body.append('csrf',csrf());body.append('keys',text);fetch('/api/terminal/input',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:body.toString()}).then(function(r){return r.json();}).then(function(d){termSetState(d.running);}).catch(function(){});}
function termConnect(on){var body=new URLSearchParams();body.append('csrf',csrf());fetch(on?'/api/terminal/connect':'/api/terminal/disconnect',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:body.toString()}).then(function(r){return r.json();}).then(function(d){var e=termEls();if(e.text&&typeof d.transcript==='string'){e.text.textContent=d.transcript;if(term){term.offset=d.next||0;}}termSetState(d.running,d.notice||null);termScroll();if(d.running){termResize();}if(d.running&&e.input){e.input.focus();}if(d.running&&term){termPoll();}}).catch(function(){});}
function termHandleInput(){var e=termEls();if(!e.input){return;}var v=e.input.value;var idx=v.lastIndexOf('\n');if(idx>=0){e.input.value=v.substring(idx+1);termSend(v.substring(0,idx+1));}termRenderLine();}
function initTerminal(){var e=termEls();if(!e.out){term=null;return;}term={offset:parseInt(e.out.getAttribute('data-offset')||'0',10)};var running=e.out.getAttribute('data-running')==='1';termSetState(running);termScroll();if(e.input){e.input.addEventListener('keydown',function(ev){if(ev.key==='Enter'){ev.preventDefault();var v=e.input.value;e.input.value='';termRenderLine();termSend(v+'\n');}else if(ev.key==='Tab'){ev.preventDefault();termSend('\t');}else if(ev.ctrlKey&&(ev.key==='c'||ev.key==='C')){var sel=window.getSelection?window.getSelection().toString():'';if(!sel){ev.preventDefault();e.input.value='';termRenderLine();termSend(String.fromCharCode(3));}}});
e.input.addEventListener('input',termHandleInput);
e.input.addEventListener('keyup',termRenderLine);
e.input.addEventListener('click',termRenderLine);}
var wrap=e.out.parentElement;if(wrap){wrap.addEventListener('click',function(ev){var t=ev.target;if(t&&t.tagName==='BUTTON'){return;}if(e.input&&!e.input.disabled){e.input.focus();}});}
if(e.connect){e.connect.addEventListener('click',function(){termConnect(true);});}
if(e.disconnect){e.disconnect.addEventListener('click',function(){termConnect(false);});}
termRenderLine();termResize();window.addEventListener('resize',termResize);
if(running){termPoll();}}
var devSig=null;var devTimer=null;
function pollDevices(){if(document.hidden||!document.getElementById('device-live')){return;}fetch('/api/devices',{credentials:'same-origin'}).then(function(r){return r.json();}).then(function(d){if(devSig===null){devSig=d.signature;return;}if(d.signature!==devSig){devSig=d.signature;loadPage(window.location.pathname+window.location.search,false);}}).catch(function(){});}
function initUploads(){qsa('input[type=file][data-upload]').forEach(function(inp){inp.addEventListener('change',function(){var f=inp.files&&inp.files[0];if(!f){return;}var vol=inp.getAttribute('data-volume');var dir=inp.getAttribute('data-dir');var note=document.getElementById('upload-note');if(note){note.textContent='Uploading '+f.name+' ...';}fetch('/api/storage/upload?volume='+encodeURIComponent(vol)+'&dir='+encodeURIComponent(dir)+'&name='+encodeURIComponent(f.name),{method:'PUT',credentials:'same-origin',headers:{'X-Agt-Csrf':csrf()},body:f}).then(function(r){return r.text();}).then(function(t){if(note){note.textContent=t;}loadPage(window.location.pathname+window.location.search,false);}).catch(function(){if(note){note.textContent='Upload failed. Nothing was saved.';}});});});}
function pollDelay(live){return document.hidden?60000:live;}function scheduleOverview(){if(ovTimer){clearTimeout(ovTimer);}ovTimer=setTimeout(function(){pollOverview();scheduleOverview();},pollDelay(3000));}function scheduleDevices(){if(devTimer){clearTimeout(devTimer);}devTimer=setTimeout(function(){pollDevices();scheduleDevices();},pollDelay(4000));}document.addEventListener('visibilitychange',function(){if(!document.hidden){pollOverview();pollDevices();scheduleOverview();scheduleDevices();if(document.getElementById('pc-screen-root')&&!screenHeld){screenCapture();}}});var screenLive=true;var screenHeld=false;var screenNextCapture=0;var screenMods={};var screenHeldMods={};var screenCaps=false;var screenTimer=null;var screenBusy=false;var screenLast=null;var screenWords='';var screenMode='trackpad';var screenCursor=null;var screenQueue=[];
function screenState(words){screenWords=words;var el=document.getElementById('pc-screen-state');if(el&&words){el.textContent=words;}}
function screenSchedule(){if(screenTimer){clearTimeout(screenTimer);screenTimer=null;}if(!screenLive||screenHeld||!document.getElementById('pc-screen-root')){return;}screenNextCapture=Date.now()+2500;screenTimer=setTimeout(function(){screenTimer=null;screenCapture();},2500);}
function screenSwap(html){var main=qs('main');if(!main){return false;}if(html.indexOf('<!DOCTYPE')===0){window.location.href='/pc/screen';return false;}var keys=document.getElementById('pc-keys-input');var keep=keys?keys.value:'';var focused=keys&&document.activeElement===keys;var y=window.scrollY||0;main.innerHTML=html;initPage();var next=document.getElementById('pc-keys-input');if(next){if(keep){next.value=keep;}if(focused){next.focus();try{next.setSelectionRange(next.value.length,next.value.length);}catch(e){}}}window.scrollTo(0,y);return true;}
function screenPost(data,refreshAfter){if(screenBusy){var queuedOp=data.get('op')||'';if(queuedOp==='input_keys'||queuedOp==='input_mouse'){screenQueue.push({data:data,refreshAfter:refreshAfter});}return;}screenBusy=true;if(screenTimer){clearTimeout(screenTimer);screenTimer=null;}fragFetch('/pc/action',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:data.toString()}).then(function(res){return res.text();}).then(function(text){var held=text.indexOf('Your word is needed')>=0;var ok=screenSwap(text);screenBusy=false;if(!ok){return;}if(held){screenHeld=true;screenLive=false;var live=document.getElementById('pc-live-state');if(live){live.textContent='Approval needed';}screenState('Your word is needed first. Open Approvals to approve or refuse. Nothing ran yet, and live refresh has stopped.');return;}if(screenQueue.length){var next=screenQueue.shift();screenPost(next.data,next.refreshAfter);}else if(refreshAfter){screenCapture();}else{screenSchedule();}}).catch(function(){screenBusy=false;screenState('That did not reach the phone. Nothing was sent. Try again.');if(screenQueue.length){var next=screenQueue.shift();screenPost(next.data,next.refreshAfter);}else{screenSchedule();}});}
function screenFields(op){var data=new URLSearchParams();data.append('csrf',csrf());data.append('op',op);data.append('section','screen');return data;}
function screenCapture(){if(!document.getElementById('pc-screen-root')){screenLive=false;return;}if(screenHeld){return;}screenLive=true;if(screenBusy){screenSchedule();return;}if(document.hidden){screenSchedule();return;}screenNextCapture=Date.now()+2500;screenPost(screenFields('screen_capture'),false);}
function screenMouse(action,x,y,toX,toY,direction){var data=screenFields('input_mouse');data.append('mouseAction',action);if(x!==null&&x!==undefined){data.append('x',String(x));data.append('y',String(y));}if(toX!==null&&toX!==undefined){data.append('toX',String(toX));data.append('toY',String(toY));}if(direction){data.append('direction',direction);data.append('amount','3');}screenPost(data,true);}
function screenScaled(img,e){var rect=img.getBoundingClientRect();var natW=parseInt(img.getAttribute('data-screen-width')||'0',10)||img.naturalWidth||rect.width;var natH=parseInt(img.getAttribute('data-screen-height')||'0',10)||img.naturalHeight||rect.height;var scale=Math.min(rect.width/natW,rect.height/natH);var dispW=natW*scale;var dispH=natH*scale;var left=rect.left+(rect.width-dispW)/2;var top=rect.top+(rect.height-dispH)/2;var px=e.clientX-left;var py=e.clientY-top;if(px<0||py<0||px>dispW||py>dispH){return null;}var x=Math.round(px/dispW*natW);var y=Math.round(py/dispH*natH);x=Math.max(0,Math.min(natW-1,x));y=Math.max(0,Math.min(natH-1,y));return {x:x,y:y};}
function screenGeom(img){var rect=img.getBoundingClientRect();var natW=parseInt(img.getAttribute('data-screen-width')||'0',10)||img.naturalWidth||rect.width;var natH=parseInt(img.getAttribute('data-screen-height')||'0',10)||img.naturalHeight||rect.height;var scale=Math.min(rect.width/natW,rect.height/natH);var dispW=natW*scale;var dispH=natH*scale;return {natW:natW,natH:natH,dispW:dispW,dispH:dispH,left:(rect.width-dispW)/2,top:(rect.height-dispH)/2,rect:rect};}
function screenCursorPaint(img){if(!img){return;}var g=screenGeom(img);if(!screenCursor){screenCursor={x:Math.round(g.natW/2),y:Math.round(g.natH/2)};}screenCursor.x=Math.max(0,Math.min(g.natW-1,screenCursor.x));screenCursor.y=Math.max(0,Math.min(g.natH-1,screenCursor.y));var el=document.getElementById('pc-cursor');if(el){el.style.left=(g.left+screenCursor.x/g.natW*g.dispW)+'px';el.style.top=(g.top+screenCursor.y/g.natH*g.dispH)+'px';}screenLast={x:screenCursor.x,y:screenCursor.y};}
function screenSetMode(mode){screenMode=mode;var t=document.getElementById('pc-mode-trackpad');var d=document.getElementById('pc-mode-direct');if(t){t.setAttribute('aria-pressed',mode==='trackpad'?'true':'false');}if(d){d.setAttribute('aria-pressed',mode==='direct'?'true':'false');}screenState(mode==='trackpad'?'Trackpad mode. Drag a finger on the picture to move the cursor, tap to click, press and hold for right click, two fingers to scroll. The mouse pointer on the picture is the cursor.':'Direct touch mode. Tap the picture to move and click there, press and hold for right click, drag on the picture to drag, two fingers to scroll.');}
function screenKeyboardPaint(){qsa('.pc-special-key').forEach(function(btn){var mod=btn.getAttribute('data-modifier');if(mod){btn.setAttribute('aria-pressed',(screenMods[mod]||screenHeldMods[mod])?'true':'false');}});var armed=[];['ctrl','alt','win'].forEach(function(mod){if(screenMods[mod]||screenHeldMods[mod]){armed.push(mod==='win'?'Win':mod.charAt(0).toUpperCase()+mod.slice(1));}});var state=document.getElementById('pc-keyboard-state');if(state){state.textContent=armed.length?('Armed: '+armed.join(' + ')+'. Type the next key on your phone keyboard, or tap a special key. Tap the modifier again to release it.'):'Your phone keyboard drives the computer. Tap the typing field and every keystroke streams live. Tap Ctrl, Alt or Win first when you need a combo.';}}
function screenSendKey(key){var mods=[];['ctrl','alt','win','shift'].forEach(function(mod){if(screenMods[mod]||screenHeldMods[mod]){mods.push(mod);}});var data=screenFields('input_keys');data.append('key',key);data.append('modifiers',mods.join(','));screenState('Sending '+(mods.length?mods.join(' + ')+' + ':'')+key+' to the focused computer.');screenMods={};Object.keys(screenHeldMods).forEach(function(mod){screenHeldMods[mod].used=true;});screenKeyboardPaint();screenPost(data,true);}
function screenSendText(text){if(!text){return;}var armed=['ctrl','alt','win'].some(function(mod){return screenMods[mod]||screenHeldMods[mod];});if(armed&&text.length===1){var key=text.toLowerCase();if(/^[a-z0-9]$/.test(key)){if(text!==key){screenMods.shift=true;}screenSendKey(key);return;}}var data=screenFields('input_keys');data.append('keys',text);screenState('Typing on the focused computer.');screenPost(data,true);}
function initKeyboard(){var input=document.getElementById('pc-keys-input');screenKeyboardPaint();if(input&&!input.dataset.streaming){input.dataset.streaming='1';var previous=input.value||'';input.addEventListener('input',function(){var current=input.value;var shared=0;while(shared<previous.length&&shared<current.length&&previous.charAt(shared)===current.charAt(shared)){shared++;}var removed=previous.length-shared;var added=current.substring(shared);previous=current;for(var i=0;i<removed;i++){screenSendKey('backspace');}if(added){screenSendText(added);}if(current.length>240){previous=current.substring(current.length-120);input.value=previous;}});input.addEventListener('keydown',function(e){var key='';if(e.key==='Enter'){key='enter';}else if(e.key==='Tab'){key='tab';}else if(e.key==='Escape'){key='esc';}else if(e.key==='ArrowLeft'){key='left';}else if(e.key==='ArrowUp'){key='up';}else if(e.key==='ArrowDown'){key='down';}else if(e.key==='ArrowRight'){key='right';}else if(e.key==='Backspace'&&!input.value){key='backspace';}if(key){e.preventDefault();if(e.ctrlKey){screenMods.ctrl=true;}if(e.altKey){screenMods.alt=true;}if(e.metaKey){screenMods.win=true;}if(e.shiftKey&&key!=='enter'&&key!=='tab'){screenMods.shift=true;}screenSendKey(key);return;}if((e.ctrlKey||e.altKey||e.metaKey)&&e.key&&e.key.length===1){e.preventDefault();if(e.ctrlKey){screenMods.ctrl=true;}if(e.altKey){screenMods.alt=true;}if(e.metaKey){screenMods.win=true;}if(e.shiftKey){screenMods.shift=true;}screenSendKey(e.key.toLowerCase());}});}qsa('.pc-special-key').forEach(function(btn){var key=btn.getAttribute('data-key')||'';var mod=btn.getAttribute('data-modifier');btn.addEventListener('pointerdown',function(e){e.preventDefault();btn.classList.add('pc-key-down');if(mod){screenHeldMods[mod]={id:e.pointerId,used:false};screenKeyboardPaint();}else{screenSendKey(key);}});function release(e){btn.classList.remove('pc-key-down');if(!mod||!screenHeldMods[mod]||screenHeldMods[mod].id!==e.pointerId){return;}var held=screenHeldMods[mod];delete screenHeldMods[mod];if(!held.used){screenMods[mod]=!screenMods[mod];}screenKeyboardPaint();var field=document.getElementById('pc-keys-input');if(field){field.focus();}}btn.addEventListener('pointerup',function(e){e.preventDefault();release(e);});btn.addEventListener('pointercancel',function(e){release(e);});});}
function initScreen(){var root=document.getElementById('pc-screen-root');if(!root){screenLive=false;if(screenTimer){clearTimeout(screenTimer);screenTimer=null;}return;}screenLive=!screenHeld;initKeyboard();var modeT=document.getElementById('pc-mode-trackpad');var modeD=document.getElementById('pc-mode-direct');if(modeT){modeT.addEventListener('click',function(){screenSetMode('trackpad');});}if(modeD){modeD.addEventListener('click',function(){screenSetMode('direct');});}if(screenWords){screenState(screenWords);}qsa('form',root).forEach(function(f){f.addEventListener('submit',function(ev){ev.preventDefault();ev.stopPropagation();var data=new URLSearchParams();new FormData(f).forEach(function(v,k){data.append(k,v);});var op=data.get('op')||'';if(op==='input_mouse'&&data.get('mouseAction')==='scroll'&&screenLast){data.append('x',String(screenLast.x));data.append('y',String(screenLast.y));}if(op==='input_keys'){screenState('Your phone keyboard is streaming to the focused computer.');return;}screenPost(data,op!=='screen_capture');});});var img=document.getElementById('pc-screen-img');if(img){screenCursorPaint(img);var pointers={};var down=null;var longTimer=null;var longDone=false;var twoFinger=null;function pointerCount(){return Object.keys(pointers).length;}function clearLong(){if(longTimer){clearTimeout(longTimer);longTimer=null;}}img.addEventListener('pointerdown',function(e){e.preventDefault();try{img.setPointerCapture(e.pointerId);}catch(err){}pointers[e.pointerId]={clientX:e.clientX,clientY:e.clientY};if(pointerCount()===2){clearLong();down=null;var pts=Object.keys(pointers).map(function(k){return pointers[k];});twoFinger={lastY:(pts[0].clientY+pts[1].clientY)/2,acc:0};screenState('Two finger scroll. Slide both fingers up or down.');return;}if(pointerCount()>2){return;}var at=screenScaled(img,e);if(screenMode==='direct'&&!at){return;}if(screenMode==='direct'){screenCursor=at;screenCursorPaint(img);}down={at:at,clientX:e.clientX,clientY:e.clientY,lastX:e.clientX,lastY:e.clientY,moved:false};longDone=false;clearLong();longTimer=setTimeout(function(){if(down&&!longDone&&pointerCount()===1){longDone=true;var place=screenMode==='trackpad'?screenCursor:down.at;screenState('Right click sent to the computer.');if(navigator.vibrate){navigator.vibrate(20);}screenMouse('right',place.x,place.y);}},550);});img.addEventListener('pointermove',function(e){if(pointers[e.pointerId]){pointers[e.pointerId]={clientX:e.clientX,clientY:e.clientY};}if(twoFinger&&pointerCount()>=2){var pts=Object.keys(pointers).map(function(k){return pointers[k];});var midY=(pts[0].clientY+pts[1].clientY)/2;twoFinger.acc+=midY-twoFinger.lastY;twoFinger.lastY=midY;if(Math.abs(twoFinger.acc)>=28){var direction=twoFinger.acc<0?'down':'up';twoFinger.acc=0;screenState('Scroll '+direction+' sent to the computer.');screenMouse('scroll',screenCursor?screenCursor.x:null,screenCursor?screenCursor.y:null,null,null,direction);}return;}if(!down){return;}var dx=e.clientX-down.clientX;var dy=e.clientY-down.clientY;if(dx*dx+dy*dy>144){down.moved=true;clearLong();}if(screenMode==='trackpad'){var g=screenGeom(img);var gain=1.7*g.natW/Math.max(1,g.dispW);screenCursorPaint(img);screenCursor.x=Math.round(screenCursor.x+(e.clientX-down.lastX)*gain);screenCursor.y=Math.round(screenCursor.y+(e.clientY-down.lastY)*gain);screenCursorPaint(img);}else{var at=screenScaled(img,e);if(at){screenCursor=at;screenCursorPaint(img);}}down.lastX=e.clientX;down.lastY=e.clientY;});function endPointer(e,cancelled){delete pointers[e.pointerId];clearLong();if(twoFinger){if(pointerCount()===0){twoFinger=null;}down=null;return;}if(!down){return;}var start=down;down=null;if(cancelled||longDone){return;}if(screenMode==='trackpad'){screenCursorPaint(img);if(start.moved){screenState('Cursor moved on the computer.');screenMouse('move',screenCursor.x,screenCursor.y);}else{screenState('Tap sent. The mouse clicked at the cursor.');screenMouse('move_click',screenCursor.x,screenCursor.y);}return;}var at=screenScaled(img,e)||start.at;screenCursor=at;screenCursorPaint(img);if(start.moved){screenState('Drag sent to the computer.');screenMouse('drag',start.at.x,start.at.y,at.x,at.y);}else{screenState('Tap sent. The mouse moved and clicked there.');screenMouse('move_click',at.x,at.y);}}img.addEventListener('pointerup',function(e){e.preventDefault();endPointer(e,false);});img.addEventListener('pointercancel',function(e){endPointer(e,true);});var wheelAcc=0;img.addEventListener('wheel',function(e){e.preventDefault();var at=screenScaled(img,e);if(at&&screenMode==='direct'){screenCursor=at;screenCursorPaint(img);}wheelAcc+=e.deltaY;if(Math.abs(wheelAcc)<40){return;}var direction=wheelAcc>0?'down':'up';wheelAcc=0;screenState('Scroll '+direction+' sent to the computer.');screenMouse('scroll',screenCursor?screenCursor.x:null,screenCursor?screenCursor.y:null,null,null,direction);},{passive:false});}if(screenLive&&!screenBusy&&!screenTimer){if(Date.now()>=screenNextCapture){screenCapture();}else{screenSchedule();}}}
function initPage(){initTerminal();initUploads();initScreen();if(document.getElementById('device-live')){pollDevices();scheduleDevices();}if(document.getElementById('ov-hero-sub')){pollOverview();scheduleOverview();}}
initPage();
})();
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

    /** The hidden CSRF field one state changing form
     * carries: the session's token, echoed back on the post
     * so the server can match it against the hash the
     * session record keeps. An empty token renders no field
     * at all, which is what every pre session page (and any
     * render the server could not verify a token for) gets:
     * its posts are then refused, never silently accepted. */
    fun csrfField(csrf: String): String =
        if (csrf.isEmpty()) {
            ""
        } else {
            """<input type="hidden" name="csrf" value="${Html.esc(csrf)}">"""
        }

    internal fun deviceShell(
        title: String, theme: String, active: String, body: String,
        layout: String, csrf: String, spaceBar: String = ""
    ): String = shell(
        title, theme, active, true,
        """<div class="device-page">$body</div>""", "", layout, csrf,
        spaceBar
    )

    internal fun deviceNotice(notice: String?, ok: Boolean = true): String =
        noticeHtml(notice, ok)

    private fun shell(
        title: String,
        theme: String,
        active: String,
        authed: Boolean,
        body: String,
        headExtra: String = "",
        layout: String = "sidebar",
        csrf: String = "",
        spaceBar: String = ""
    ): String {
        val layoutClass = if (layout == "topbar") "layout topbar" else "layout"
        val frame = if (authed) {
            fun item(key: String, href: String, iconSvg: String, label: String): String {
                val cls = if (key == active) " class=\"active\"" else ""
                return """<a href="$href"$cls>$iconSvg<span>$label</span></a>"""
            }
            val nav = """<nav>""" +
                item("home", "/", ICON_GRID, "Overview") +
                item("space", "/space", ICON_PC, "Device spaces") +
                item("fleet", "/fleet", ICON_USERS, "Fleet") +
                """<div class="nav-group">Services and data</div>""" +
                item("deployments", "/deployments", ICON_LAYERS, "Deployments") +
                item("addons", "/addons", ICON_BOX, "Add ons") +
                item("vault", "/vault", ICON_LOCK, "Vault") +
                item("registry", "/registry", ICON_SEARCH, "Registry") +
                item("agents", "/agents", ICON_USERS, "Agents") +
                item("installations", "/installations", ICON_DOWNLOAD, "Installations") +
                item("updates", "/updates", ICON_REFRESH, "Updates") +
                item("logs", "/logs", ICON_LOGS, "Logs") +
                item("timeline", "/timeline", ICON_CLOCK, "Timeline") +
                item("storage", "/storage", ICON_STORAGE, "Storage") +
                item("usb", "/usb", ICON_STORAGE, "USB") +
                item("sd", "/sd", ICON_STORAGE, "SD card") +
                item("ram", "/ram", ICON_GAUGE, "RAM reliever") +
                item("pc", "/pc", ICON_PC, "PC") +
                item("databases", "/databases", ICON_BOX, "Databases") +
                item("domains", "/domains", ICON_SEARCH, "Domains") +
                """<div class="nav-group">System</div>""" +
                item("extension", "/extension", ICON_SPARK, "Extension") +
                item("resources", "/resources", ICON_GAUGE, "Resources") +
                item("macros", "/macros", ICON_PADS, "MacroPads") +
                item("terminal", "/terminal", ICON_TERMINAL, "Terminal") +
                item("settings", "/settings", ICON_SLIDERS, "Settings") +
                "</nav>"
            val signOut =
                """<form method="post" action="/signout">${csrfField(csrf)}<button type="submit" class="side-btn" aria-label="Sign out">$ICON_OUT<span>Sign out</span></button></form>"""
            val aside = """<aside class="side">
<div class="brand">${ICON_LAYERS}<span>AGT</span></div>
$nav
<div class="side-foot">${themeSideForm(theme)}$signOut</div>
</aside>"""
            if (layout == "topbar") {
                """<div class="$layoutClass">$aside
<main>$spaceBar$body</main></div>"""
            } else {
                // The mobile drawer, pure CSS: the hidden
                // checkbox is the state, the mobile bar's
                // label is the menu button, and the scrim
                // label dims the page and closes the drawer
                // when tapped. On wide screens the checkbox,
                // bar and scrim are invisible and the aside
                // is the fixed sidebar, exactly as before.
                """<div class="$layoutClass"><input type="checkbox" id="nav-toggle" class="nav-check" aria-hidden="true">
<header class="mobile-bar"><label for="nav-toggle" class="menu-btn" aria-label="Open menu">${ICON_MENU}<span>Menu</span></label><div class="brand">${ICON_LAYERS}<span>AGT</span></div><span class="page-title">${Html.esc(title)}</span></header>
$aside
<label for="nav-toggle" class="scrim" aria-hidden="true"></label>
<main>$spaceBar$body</main></div>"""
            }
        } else {
            """<header class="topbar"><div class="bar">
<div class="brand">${ICON_LAYERS}<span>AGT</span></div>
<div class="actions">${themeForm(theme)}</div>
</div></header>
<main class="plain">$body</main>"""
        }
        val csrfMeta = if (authed && csrf.isNotEmpty()) {
            """<meta name="agt-csrf" content="${Html.esc(csrf)}">"""
        } else {
            ""
        }
        val appScript = if (authed) {
            "<script>" + APP_JS + "</script>"
        } else {
            ""
        }
        return """<!DOCTYPE html>
<html lang="en" data-theme="${Html.esc(theme)}">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${Html.esc(title)} · AGT Dashboard</title>
<link rel="icon" type="image/svg+xml" href="/favicon.svg">
<link rel="shortcut icon" type="image/svg+xml" href="/favicon.ico">
<style>$CSS</style>
$csrfMeta
$headExtra</head>
<body>
$frame
$appScript
</body>
</html>"""
    }

    // ---- metric cards ----

    /** An inline SVG sparkline for one series, or nothing
     * when the series cannot draw one yet. The points are
     * generated numbers from MetricFormat, never page
     * data, so they need no escaping. */
    private fun sparkline(
        values: List<Double>,
        stroke: String,
        id: String = ""
    ): String {
        val points = MetricFormat.sparklinePoints(values, 100, 56)
        val idAttr = if (id.isEmpty()) "" else """ id="$id""""
        // The chart element always renders, empty grid
        // included: a missing element was the trap that
        // left Overview chartless on first paint and gave
        // the live script nothing to fill.
        val line = if (points.isEmpty()) "" else
            """<polygon points="${sparkArea(points)}" fill="$stroke" fill-opacity="0.16"/><polyline points="$points" fill="none" stroke="$stroke" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>"""
        return """<svg class="spark"$idAttr viewBox="0 0 100 56" preserveAspectRatio="none" aria-hidden="true">${sparkGrid()}$line</svg>"""
    }

    /** The chart grid behind a metric sparkline: three
     * faint rules and the baseline, so the line reads as a
     * chart at a glance instead of a scratch. */
    private fun sparkGrid(): String =
        """<line x1="0" y1="14" x2="100" y2="14" stroke="var(--border)" stroke-width="0.6"/><line x1="0" y1="28" x2="100" y2="28" stroke="var(--border)" stroke-width="0.6"/><line x1="0" y1="42" x2="100" y2="42" stroke="var(--border)" stroke-width="0.6"/><line x1="0" y1="55.4" x2="100" y2="55.4" stroke="var(--border)" stroke-width="0.8"/>"""

    /** The filled area under a sparkline: the line points
     * closed down to the baseline. */
    private fun sparkArea(points: String): String {
        val first = points.substringBefore(' ').substringBefore(',')
        val last = points.substringAfterLast(' ').substringBefore(',')
        return "$first,56 $points $last,56"
    }

    /** A pure CSS progress bar at a real percent: the
     * final width rides in the --w custom property and the
     * stylesheet's fillgrow keyframes animate the bar from
     * zero to it on load. */
    private fun bar(percent: Double, fillClass: String): String =
        """<div class="track"><div class="fill $fillClass" style="--w:${MetricFormat.barWidth(percent)}%"></div></div>"""

    private fun metricCard(
        iconSvg: String,
        label: String,
        value: String,
        unit: String,
        extra: String,
        key: String = ""
    ): String {
        val idAttr = if (key.isEmpty()) "" else """ data-metric="$key""""
        val valueId = if (key.isEmpty()) "" else """ id="mv-$key""""
        return """<div class="metric"$idAttr><div class="metric-head">$iconSvg<span>${Html.esc(label)}</span></div><div class="metric-value"$valueId>${Html.esc(value)}<span class="unit">${Html.esc(unit)}</span></div>$extra</div>"""
    }

    /** A two line sparkline: the download series and the
     * upload series drawn in one box, the way the reference
     * Overview draws its network card. Either series may be
     * too short to draw, in which case its line is simply
     * absent and the other still draws. */
    private fun sparklinePair(
        first: List<Double>,
        second: List<Double>
    ): String {
        val firstPoints = MetricFormat.sparklinePoints(first, 100, 56)
        val secondPoints = MetricFormat.sparklinePoints(second, 100, 56)
        // Always render the chart box, grid included, even
        // before either series can draw a line.
        val firstLine = if (firstPoints.isEmpty()) {
            ""
        } else {
            """<polygon points="${sparkArea(firstPoints)}" fill="var(--emerald)" fill-opacity="0.14"/><polyline points="$firstPoints" fill="none" stroke="var(--emerald)" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>"""
        }
        val secondLine = if (secondPoints.isEmpty()) {
            ""
        } else {
            """<polyline points="$secondPoints" fill="none" stroke="var(--gold)" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>"""
        }
        return """<svg class="spark" id="ms-network" viewBox="0 0 100 56" preserveAspectRatio="none" aria-hidden="true">${sparkGrid()}$firstLine$secondLine</svg>"""
    }

    /** A progress bar the live script can repaint: the same
     * bar as [bar], carrying the element id the Overview
     * poll targets. */
    private fun barLive(percent: Double, fillClass: String, key: String): String =
        """<div class="track"><div class="fill $fillClass" id="mb-$key" style="--w:${MetricFormat.barWidth(percent)}%"></div></div>"""

    /** A caption the live script can rewrite, carrying the
     * element id the Overview poll targets. */
    private fun captionLive(text: String, key: String): String =
        """<div class="metric-cap" id="mc-$key">${Html.esc(text)}</div>"""

    private fun caption(text: String): String =
        """<div class="metric-cap">${Html.esc(text)}</div>"""

    /** The Overview's metric cards, one per reading the
     * metrics actually carry, in the reference order: CPU,
     * temperature, network, battery, memory, storage. */
    private fun metricCards(
        metrics: DeviceMetrics,
        widgets: Set<String>? = null
    ): String {
        // The Settings widget choice: null shows every card
        // the readings support; a saved choice shows only
        // the cards it names (a reading still gates its own
        // card, exactly as before).
        fun on(key: String): Boolean = widgets == null || key in widgets
        val cards = StringBuilder()

        if (on("cpu")) {
            val cap = metrics.cpuCores?.let {
                captionLive("AGT app, $it cores", "cpu")
            } ?: captionLive("AGT app", "cpu")
            cards.append(
                metricCard(
                    ICON_CPU, "CPU load",
                    metrics.cpuLoadPercent?.let {
                        MetricFormat.oneDecimal(it)
                    } ?: "waiting",
                    if (metrics.cpuLoadPercent != null) "%" else "",
                    sparkline(metrics.cpuSeries, "var(--gold)", "ms-cpu") + cap,
                    key = "cpu"
                )
            )
        }

        val tempValue = metrics.cpuTempC ?: metrics.batteryTempC
        if (tempValue != null && on("temperature")) {
            val cap = when {
                metrics.cpuTempC != null && metrics.batteryTempC != null ->
                    captionLive(
                        "CPU, battery ${MetricFormat.temp(metrics.batteryTempC)} °C",
                        "temperature"
                    )
                metrics.cpuTempC != null -> captionLive("CPU temperature", "temperature")
                else -> captionLive("Battery temperature", "temperature")
            }
            cards.append(
                metricCard(
                    ICON_THERM, "Temperature",
                    MetricFormat.temp(tempValue), "°C",
                    barLive(tempValue, "amber", "temperature") + cap,
                    key = "temperature"
                )
            )
        }

        if (on("network")) {
            val (value, unit) = metrics.networkDownBps?.let {
                MetricFormat.rateParts(it)
            } ?: ("waiting" to "")
            val cap = metrics.networkUpBps?.let {
                captionLive("Upload ${MetricFormat.rate(it)} · whole phone", "network")
            } ?: captionLive("Whole phone", "network")
            cards.append(
                metricCard(
                    ICON_NET, "Network download",
                    value, unit,
                    sparklinePair(metrics.networkDownSeries, metrics.networkUpSeries) + cap,
                    key = "network"
                )
            )
        }

        if (on("battery")) metrics.batteryPercent?.let { percent ->
            val cap = when (metrics.batteryCharging) {
                true -> captionLive("Charging", "battery")
                false -> captionLive("On battery", "battery")
                null -> ""
            }
            cards.append(
                metricCard(
                    ICON_BATTERY, "Battery",
                    percent.toString(), "%",
                    barLive(percent.toDouble(), "green", "battery") + cap,
                    key = "battery"
                )
            )
        }

        val memoryUsed = metrics.memoryUsedBytes
        val memoryTotal = metrics.memoryTotalBytes
        if (memoryUsed != null && memoryTotal != null && on("memory")) {
            MetricFormat.percent(memoryUsed, memoryTotal)?.let { pct ->
                val free = memoryTotal - memoryUsed
                cards.append(
                    metricCard(
                        ICON_MEMORY, "Memory in use",
                        MetricFormat.gb(memoryUsed),
                        "/ ${MetricFormat.gb(memoryTotal)} GB",
                        barLive(pct, "green", "memory") +
                            captionLive("${MetricFormat.gb(free)} GB free", "memory"),
                        key = "memory"
                    )
                )
            }
        }

        val storageUsed = metrics.storageUsedBytes
        val storageTotal = metrics.storageTotalBytes
        if (storageUsed != null && storageTotal != null && on("storage")) {
            MetricFormat.percent(storageUsed, storageTotal)?.let { pct ->
                val free = storageTotal - storageUsed
                cards.append(
                    metricCard(
                        ICON_STORAGE, "Storage in use",
                        MetricFormat.gb(storageUsed),
                        "/ ${MetricFormat.gb(storageTotal)} GB",
                        barLive(pct, "green", "storage") +
                            captionLive("${MetricFormat.gb(free)} GB free", "storage"),
                        key = "storage"
                    )
                )
            }
        }

        if (cards.isEmpty()) return ""
        return """<div class="metrics">""" + cards.toString() + "</div>"
    }

    // ---- pages ----

    /** The first run setup page: what the home page serves
     * while no password is set (dashboard setup build).
     * Three fields: the setup code the phone's own Settings
     * screen shows, and the new password twice. Styled
     * exactly as the sign in page, because it is the same
     * door at an earlier moment: before a password exists,
     * this is the page that creates it. It carries no data
     * from any store; the code is typed in, never printed
     * here. [error] rides the same error block the sign in
     * page uses. */
    fun setup(
        theme: String,
        error: String?,
        layout: String = "sidebar"
    ): String {
        val errorHtml = if (error != null) {
            """<div class="error">${Html.esc(error)}</div>"""
        } else {
            ""
        }
        val body = """<div class="center"><div class="panel">
<div class="lock">$ICON_LOCK</div>
<h1>AGT Dashboard</h1>
<p>This dashboard has no password yet. Enter the setup code shown in the AGT app on this phone, under Settings, and choose the dashboard password.</p>
<form method="post" action="/setup">
<label for="code">Setup code</label>
<input type="text" id="code" name="code" autocomplete="off" autocapitalize="characters" required>
<label for="pw">New password</label>
<input type="password" id="pw" name="password" autocomplete="new-password" required>
<label for="pw2">Confirm password</label>
<input type="password" id="pw2" name="confirm" autocomplete="new-password" required>
<button type="submit" class="primary">Set password</button>
$errorHtml
</form>
</div></div>"""
        return shell("Set up", theme, "", authed = false, body = body, layout = layout)
    }

    /** The sign in page. The form posts the password alone:
     * no token field, no cookie to return, so the saved
     * login passes from any browser (see DashboardServer).
     * [csrfToken] stays only so an older caller passing one
     * still renders the field it asked for; the server
     * passes none. */
    fun signIn(
        theme: String,
        error: String?,
        layout: String = "sidebar",
        csrfToken: String = ""
    ): String {
        val errorHtml = if (error != null) {
            """<div class="error">${Html.esc(error)}</div>"""
        } else {
            ""
        }
        val body = """<div class="center"><div class="panel">
<div class="lock">$ICON_LOCK</div>
<h1>AGT Dashboard</h1>
<p>Enter the dashboard password to continue.</p>
<form method="post" action="/signin">${csrfField(csrfToken)}
<label for="pw">Password</label>
<input type="password" id="pw" name="password" autocomplete="current-password" required>
<button type="submit" class="primary">Sign in</button><canvas id="novaSpiral" width="640" height="260" style="width:100%;background:transparent"></canvas><script>(function(){var c=document.getElementById("novaSpiral"),x=c.getContext("2d"),t=0,cols=["#e6c200","#ff2a2a","#ff6ec7","#3fbf2f"];function d(){t+=.014;x.clearRect(0,0,640,260);for(var i=0;i<1200;i++){var a=i*.31+t*2.4,r=6+i*.18,as=(Math.sin(t*1.7+i*.002)+1)/2,rr=r*(.18+.82*as),w=Math.sin(a*5+t*6)*20*(1-as),px=320+Math.cos(a)*(rr+w),py=130+Math.sin(a)*rr*.55+Math.cos(a*3+t*5)*16,z=Math.sin(a+t*4);x.beginPath();x.arc(px,py,Math.max(.4,1.4+z*1.3),0,7);x.fillStyle=cols[i%4];x.globalAlpha=.6+Math.abs(z)*.4;x.fill()}requestAnimationFrame(d)}d()})()</script>
$errorHtml
</form>
</div></div>"""
        return shell("Sign in", theme, "", authed = false, body = body, layout = layout)
    }

    /** The Overview's Connections row: one card per leg,
     * its state as a badge (an empty state reads unknown)
     * and its plain detail line. An empty list renders
     * nothing, so a data source with no legs wired keeps
     * the Overview exactly as it was. */
    private fun connectionsHtml(connections: List<ConnectionView>): String {
        if (connections.isEmpty()) return ""
        val cards = connections.joinToString("\n") { c ->
            val state = c.state.ifEmpty { "unknown" }
            """<div class="card" data-conn="${Html.esc(c.name)}"><div class="label">${Html.esc(c.name)}</div><div class="val"><span class="badge ${statusClass(state)}">${Html.esc(state)}</span></div><div class="metric-cap">${Html.esc(c.detail)}</div></div>"""
        }
        return """<h2 class="section">Connections</h2>
<div class="cards">
$cards
</div>
"""
    }

    /** Watchdog heartbeat truth. No fake green: a
     * heartbeat that has not ticked says so, missing
     * names stand plain, held work names its reason. */
    fun watchdogHtml(w: WatchdogView, nowMs: Long): String {
        if (w.tickCount == 0L) {
            return """<h2 class="section">Watchdog heartbeat</h2>
<div class="hero"><div class="hero-title">Heartbeat has not ticked yet</div><p class="hero-sub">The desired state reconciler ticks on the sync cadence inside AGT. This card fills with its real reading on the first tick.</p></div>
"""
        }
        val ageSec = ((nowMs - w.lastTickAtMs) / 1000).coerceAtLeast(0)
        val state = when {
            w.missingNames.isEmpty() -> "holding"
            w.heldNames.size >= w.missingNames.size -> "held"
            else -> "healing"
        }
        val missing = if (w.missingNames.isEmpty()) {
            "Nothing meant to be up is missing."
        } else {
            "Missing: " + w.missingNames.joinToString(", ")
        }
        val held = if (w.heldNames.isEmpty()) {
            ""
        } else {
            "<div class=\"fleet-dim\">Held: " +
                Html.esc(w.heldNames.joinToString("; ")) + "</div>"
        }
        val heal = if (w.lastHealName.isBlank()) {
            "No heal yet this run."
        } else {
            "Last heal: " + Html.esc(w.lastHealName)
        }
        val oom = w.oomScoreAdj?.let {
            " Memory killer score " + it + "."
        } ?: ""
        return """<h2 class="section">Watchdog heartbeat</h2>
<div class="hero"><div class="hero-top"><span class="dot"></span><span class="hero-title">Desired state ${Html.esc(state)}</span></div>
<p class="hero-sub">${w.runningCount} of ${w.desiredCount} meant to be up are running. Last tick ${ageSec}s ago, tick ${w.tickCount}. Watchers standing: ${w.watcherCount}. Fleet peers ${w.fleetOnline} of ${w.fleetPeers} answering, ${w.fleetQueued} waiting.$oom</p>
<div class="fleet-dim">${Html.esc(missing)}</div>$held<div class="fleet-dim">$heal</div></div>
"""
    }

    /** The Overview: the device line under the title, the
     * hero status card, the metric cards for the readings
     * the phone actually carries, and the store counts as
     * the services cards. */
    fun home(
        status: HostStatus,
        metrics: DeviceMetrics,
        theme: String,
        layout: String = "sidebar",
        widgets: Set<String>? = null,
        connections: List<ConnectionView> = emptyList(),
        csrf: String = "",
        watchdog: WatchdogView = WatchdogView(),
        nowMs: Long = System.currentTimeMillis()
    ): String {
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
<p class="sub" id="ov-line">${lineParts.joinToString(" · ")}</p>
<section class="hero">
<div class="hero-top"><span class="dot"></span><span class="hero-title">Your server is online</span></div>
<p class="hero-sub" id="ov-hero-sub">${status.deploymentsRunning} of ${status.deploymentsTotal} services running$upPart</p>
<a class="hero-link" href="/deployments">Manage services $ICON_ARROW</a>
</section>
${metricCards(metrics, widgets)}
${connectionsHtml(connections)}${watchdogHtml(watchdog, nowMs)}<h2 class="section">Services</h2>
<div class="cards">
${numCard("Deployments running", status.deploymentsRunning)}
${numCard("Deployments total", status.deploymentsTotal)}
${numCard("Jobs recorded", status.jobsTotal)}
${numCard("Add ons installed", status.addonsTotal)}
${numCard("Spec version", status.specVersion.toInt())}
<div class="card"><div class="label">Device</div><div class="val">${Html.esc(status.deviceId)}</div></div>
</div>
<p class="note">Every value on this page is read live from the phone itself: the counts from its own stores, the device figures from its own counters and sensors.</p>"""
        return shell("Overview", theme, "home", authed = true, body = body, layout = layout, csrf = csrf)
    }

    /** One deployment action button: a plain form posting
     * the deployment id and the action to the action route.
     * No JavaScript; the answer is this page again with the
     * outcome shown. */
    private fun actionForm(id: String, action: String, label: String, csrf: String): String =
        """<form method="post" action="/deployments/action" class="inline-form">${csrfField(csrf)}<input type="hidden" name="id" value="${Html.esc(id)}"><input type="hidden" name="action" value="$action"><button type="submit" class="mini-btn">$label</button></form>"""

    /** The Deployments page: the header row carries the
     * gold New deployment button at its top right, linking
     * to the form's own page; below it the table with its
     * per row actions. The form itself lives on
     * [newDeployment], never dumped open here. */
    fun deployments(
        list: List<DashboardDeployment>,
        theme: String,
        layout: String = "sidebar",
        notice: String? = null,
        noticeOk: Boolean = true,
        csrf: String = ""
    ): String {
        val rows = if (list.isEmpty()) {
            """<tr><td colspan="7">No deployments on this phone yet.</td></tr>"""
        } else {
            list.joinToString("\n") { d ->
                val trigger = if (d.lastTriggerAt != null && d.lastTriggerAt > 0) {
                    "${d.lastTriggerSource ?: "trigger"} · ${formatTime(d.lastTriggerAt)}"
                } else {
                    "never"
                }
                val profile = d.activeProfile.ifEmpty { "none" }
                val address = if (d.slug.isNotEmpty()) "${d.slug}-agt.novamail.store" else "none"
                val actions = actionForm(d.id, "start", "Start", csrf) +
                    actionForm(d.id, "stop", "Stop", csrf) +
                    actionForm(d.id, "restart", "Restart", csrf)
                """<tr><td>${Html.esc(d.name)}</td><td><span class="badge ${statusClass(d.status)}">${Html.esc(d.status)}</span></td><td>${if (d.port > 0) d.port.toString() else "none"}</td><td>${Html.esc(address)}</td><td>${Html.esc(profile)}</td><td>${Html.esc(trigger)}</td><td>$actions</td></tr>"""
            }
        }
        val body = """<div class="page-head"><div><h1>Deployments</h1>
<p class="sub">${list.size} on this phone.</p></div>
<a class="btn-link" href="/deployments/new">New deployment</a></div>
${noticeHtml(notice, noticeOk)}<div class="table-wrap"><table>
<tr><th>Name</th><th>Status</th><th>Port</th><th>Address</th><th>Profile</th><th>Last trigger</th><th>Actions</th></tr>
$rows
</table></div>"""
        return shell("Deployments", theme, "deployments", authed = true, body = body, layout = layout, csrf = csrf)
    }

    /** The New deployment page: the create form on its own
     * page, reached from the Deployments page's header
     * button. It posts to the same /deployments/new route
     * the form has always posted to, so the action seam,
     * its validation and the engine create paths are
     * untouched; a failed create answers here with the
     * form still shown, a successful one answers on the
     * Deployments page. */
    fun newDeployment(
        templates: List<TemplateView>,
        profiles: List<String>,
        theme: String,
        layout: String = "sidebar",
        notice: String? = null,
        noticeOk: Boolean = true,
        csrf: String = ""
    ): String {
        val templateOptions = templates.joinToString("\n") { t ->
            """<option value="${Html.esc(t.id)}">${Html.esc(t.name)}</option>"""
        }
        val profileOptions = profiles.joinToString("\n") { p ->
            """<option value="${Html.esc(p)}">${Html.esc(p)}</option>"""
        }
        val body = """<h1>New deployment</h1>
<p class="sub">Create a deployment through the engine's own create paths.</p>
${noticeHtml(notice, noticeOk)}<div class="form-card"><form method="post" action="/deployments/new">${csrfField(csrf)}
<label for="dkind">Source</label>
<select id="dkind" name="kind">
<option value="git">Git repository</option>
<option value="template">Template</option>
</select>
<label for="dtemplate">Template (for a template source)</label>
<select id="dtemplate" name="template">
$templateOptions
</select>
<label for="dname">Name</label>
<input type="text" id="dname" name="name">
<label for="dgit">Git URL (for a git source)</label>
<input type="url" id="dgit" name="git">
<label for="dbranch">Branch (optional)</label>
<input type="text" id="dbranch" name="branch">
<label for="dcmd">Start command</label>
<input type="text" id="dcmd" name="command">
<label for="dport">Port</label>
<input type="text" id="dport" name="port" inputmode="numeric">
<label for="dprofile">Environment profile</label>
<select id="dprofile" name="profile">
<option value="">None</option>
$profileOptions
</select>
<button type="submit" class="primary">Create deployment</button></form>
<p class="note">Created through the deployment engine's own create paths, the same doors the deploy job uses, and started the same way. A profile choice copies that profile's values onto the new deployment through the engine's profile paths; the values themselves never appear on this page.</p></div>
<a class="btn-link ghost" href="/deployments">Back to deployments</a>"""
        return shell("New deployment", theme, "deployments", authed = true, body = body, layout = layout, csrf = csrf)
    }

    /** A section outcome banner: green for a landed action,
     * red for a refusal, always escaped. */
    private fun noticeHtml(notice: String?, ok: Boolean = true): String =
        notice?.let {
            val cls = if (ok) "notice" else "notice bad"
            """<div class="$cls">${Html.esc(it)}</div>""" + "\n"
        } ?: ""

    // ---- Add ons ----

    /** The Add ons page: installed add ons with their
     * candidate state and a remove button each, the
     * candidate registry, an install form (URL plus sha256
     * pin, the AddonStore install path's own inputs), and
     * the installed runtimes list. */
    fun addons(
        addons: List<LibraryAddon>,
        candidates: List<CandidateView>,
        runtimes: List<LibraryRuntime>,
        theme: String,
        layout: String = "sidebar",
        notice: String? = null,
        noticeOk: Boolean = true,
        csrf: String = ""
    ): String {
        val sb = StringBuilder()
        sb.append("<h1>Add ons</h1>\n")
        sb.append("""<p class="sub">Installed add on packages, the update candidates registered for them, and the provisioned runtimes.</p>""")
        sb.append("\n").append(noticeHtml(notice, noticeOk))
        if (addons.isEmpty()) {
            sb.append("""<div class="empty">No add ons installed on this phone.</div>""")
        } else {
            sb.append("""<div class="table-wrap"><table>""")
            sb.append("\n<tr><th>Name</th><th>Version</th><th>Update</th><th>Installed by</th><th>Actions</th></tr>\n")
            for (a in addons) {
                val update = when {
                    a.candidateVersion == null -> "no candidate"
                    else -> "candidate ${a.candidateVersion}"
                }
                sb.append("<tr><td>").append(Html.esc(a.name))
                    .append("</td><td>").append(Html.esc(a.version))
                    .append("</td><td>").append(Html.esc(update))
                    .append("</td><td>").append(Html.esc(a.installedBy))
                    .append("</td><td>")
                    .append(
                        """<form method="post" action="/addons/remove" class="inline-form">${csrfField(csrf)}<input type="hidden" name="id" value="${Html.esc(a.id)}"><button type="submit" class="mini-btn danger">Remove</button></form>"""
                    )
                    .append("</td></tr>\n")
            }
            sb.append("</table></div>")
        }
        sb.append("\n<h2 class=\"section\">Install an add on</h2>\n")
        sb.append(
            """<div class="form-card"><form method="post" action="/addons/install">""" +
                csrfField(csrf) +
                """<label for="aurl">Package URL</label>""" +
                """<input type="url" id="aurl" name="url" required>""" +
                """<label for="apin">SHA-256 pin</label>""" +
                """<input type="text" id="apin" name="sha256" required>""" +
                """<button type="submit" class="primary">Install</button></form>""" +
                """<p class="note">The package is fetched, its sha256 is checked against the pin while it lands, and only then is it placed, exactly as the add on install job does.</p></div>"""
        )
        sb.append("\n<h2 class=\"section\">Update candidates</h2>\n")
        if (candidates.isEmpty()) {
            sb.append("""<div class="empty">No update candidates are registered on this phone.</div>""")
        } else {
            sb.append("""<div class="table-wrap"><table>""")
            sb.append("\n<tr><th>Add on</th><th>Candidate version</th></tr>\n")
            for (c in candidates) {
                sb.append("<tr><td>").append(Html.esc(c.id))
                    .append("</td><td>").append(Html.esc(c.version))
                    .append("</td></tr>\n")
            }
            sb.append("</table></div>")
        }
        sb.append("\n<h2 class=\"section\">Runtimes</h2>\n")
        if (runtimes.isEmpty()) {
            sb.append("""<div class="empty">No runtimes provisioned on this phone.</div>""")
        } else {
            sb.append("""<div class="table-wrap"><table>""")
            sb.append("\n<tr><th>Runtime</th><th>Version</th><th>Installed by</th></tr>\n")
            for (r in runtimes) {
                sb.append("<tr><td>").append(Html.esc(r.name))
                    .append("</td><td>").append(Html.esc(r.version))
                    .append("</td><td>").append(Html.esc(r.installedBy))
                    .append("</td></tr>\n")
            }
            sb.append("</table></div>")
        }
        return shell("Add ons", theme, "addons", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
    }

    // ---- Registry ----

    /** The Registry: deployments and add ons together as
     * registered services, with a plain search form the
     * server answers filtered. No JavaScript. */
    fun registry(entries: List<RegistryEntry>, query: String, theme: String, layout: String = "sidebar", csrf: String = ""): String {
        val rows = if (entries.isEmpty()) {
            """<tr><td colspan="4">No registered services match.</td></tr>"""
        } else {
            entries.joinToString("\n") { e ->
                """<tr><td>${Html.esc(e.name)}</td><td>${Html.esc(e.kind)}</td><td><span class="badge ${statusClass(e.status)}">${Html.esc(e.status)}</span></td><td>${Html.esc(e.detail)}</td></tr>"""
            }
        }
        val body = """<h1>Registry</h1>
<p class="sub">Every registered service on this phone: deployments and add ons together.</p>
<form method="get" action="/registry" class="search-form"><input type="search" name="q" value="${Html.esc(query)}" placeholder="⌕ Search services" aria-label="Search services"><button type="submit" class="primary">Search</button></form>
<div class="table-wrap"><table>
<tr><th>Name</th><th>Kind</th><th>Status</th><th>Detail</th></tr>
$rows
</table></div>"""
        return shell("Registry", theme, "registry", authed = true, body = body, layout = layout, csrf = csrf)
    }

    // ---- Agents ----

    fun agents(agents: List<AgentSummary>, theme: String, layout: String = "sidebar", csrf: String = ""): String {
        val rows = if (agents.isEmpty()) {
            """<tr><td colspan="6">No agents admitted to this phone.</td></tr>"""
        } else {
            agents.joinToString("\n") { a ->
                val admitted = if (a.addedAt > 0) formatTime(a.addedAt) else "unknown"
                val activity = a.lastActivityAt?.let { formatTime(it) } ?: "never"
                """<tr><td><a href="/agents/${Html.esc(a.agentId)}">${Html.esc(a.agentId)}</a></td><td>${Html.esc(a.role)}</td><td>${Html.esc(admitted)}</td><td>${Html.esc(activity)}</td><td>${a.deploymentsOwned}</td><td>${a.jobsRun}</td></tr>"""
            }
        }
        val body = """<h1>Agents</h1>
<p class="sub">Every agent admitted to this phone, from the agent store itself.</p>
<div class="table-wrap"><table>
<tr><th>Agent</th><th>Role</th><th>Admitted</th><th>Last activity</th><th>Deployments</th><th>Jobs</th></tr>
$rows
</table></div>"""
        return shell("Agents", theme, "agents", authed = true, body = body, layout = layout, csrf = csrf)
    }

    /** One agent's page: its summary, its own deployments,
     * its recent jobs, and its links area. The links are
     * buttons only when the capability registry resolved
     * them live for this agent; the values are sensitive
     * and exist only in this render. */
    fun agentDetail(detail: AgentDetail, theme: String, layout: String = "sidebar", csrf: String = ""): String {
        val s = detail.summary
        val sb = StringBuilder()
        sb.append("<h1>").append(Html.esc(s.agentId)).append("</h1>\n")
        sb.append("""<p class="sub">Admitted agent, role """)
            .append(Html.esc(s.role)).append(".</p>\n")
        sb.append("""<div class="cards">""")
        sb.append(
            """<div class="card"><div class="label">Admitted</div><div class="val">""" +
                Html.esc(if (s.addedAt > 0) formatTime(s.addedAt) else "unknown") +
                "</div></div>"
        )
        sb.append(
            """<div class="card"><div class="label">Last activity</div><div class="val">""" +
                Html.esc(s.lastActivityAt?.let { formatTime(it) } ?: "never") +
                "</div></div>"
        )
        sb.append(
            """<div class="card"><div class="label">Deployments owned</div><div class="num">""" +
                s.deploymentsOwned + "</div></div>"
        )
        sb.append(
            """<div class="card"><div class="label">Jobs run</div><div class="num">""" +
                s.jobsRun + "</div></div>"
        )
        sb.append("</div>\n")

        sb.append("""<h2 class="section">Links</h2>""").append("\n")
        if (detail.desktopLink == null && detail.watchLink == null) {
            sb.append(
                """<div class="empty">No live desktop or watch session for this agent right now. The links appear here when a session is live.</div>"""
            )
        } else {
            // The full link text stands beside each Open button,
            // escaped, so the signed in owner can read and copy
            // the exact address from AGT itself without opening it.
            detail.desktopLink?.let {
                sb.append(
                    """<a class="btn-link" href="${Html.esc(it)}">Open desktop</a>"""
                )
                sb.append(
                    """<p class="link-text">Desktop link: ${Html.esc(it)}</p>"""
                )
            }
            detail.watchLink?.let {
                sb.append(
                    """<a class="btn-link" href="${Html.esc(it)}">Open watch</a>"""
                )
                sb.append(
                    """<p class="link-text">Watch link: ${Html.esc(it)}</p>"""
                )
            }
            sb.append(
                """<p class="note">These links are shown only on this page, to the signed in owner, and are never stored or logged.</p>"""
            )
        }

        sb.append("""<h2 class="section">Deployments</h2>""").append("\n")
        if (detail.deployments.isEmpty()) {
            sb.append("""<div class="empty">This agent owns no deployments.</div>""")
        } else {
            sb.append("""<div class="table-wrap"><table>""")
            sb.append("\n<tr><th>Name</th><th>Status</th><th>Port</th></tr>\n")
            for (d in detail.deployments) {
                sb.append("<tr><td>").append(Html.esc(d.name))
                    .append("</td><td><span class=\"badge ")
                    .append(statusClass(d.status)).append("\">")
                    .append(Html.esc(d.status))
                    .append("</span></td><td>")
                    .append(if (d.port > 0) d.port.toString() else "none")
                    .append("</td></tr>\n")
            }
            sb.append("</table></div>")
        }

        sb.append("""<h2 class="section">Recent jobs</h2>""").append("\n")
        if (detail.recentJobs.isEmpty()) {
            sb.append("""<div class="empty">No jobs from this agent yet.</div>""")
        } else {
            sb.append("""<ul class="timeline">""").append("\n")
            for (j in detail.recentJobs) {
                sb.append("<li><div class=\"when\">")
                    .append(Html.esc(formatTime(j.at)))
                    .append("</div><div class=\"what\">")
                    .append(Html.esc(j.kind)).append(" · ")
                    .append(Html.esc(j.status))
                    .append("</div><div class=\"detail\">")
                    .append(Html.esc(j.summary))
                    .append("</div></li>\n")
            }
            sb.append("</ul>")
        }
        return shell(
            "Agent ${s.agentId}", theme, "agents", authed = true,
            body = sb.toString(), layout = layout, csrf = csrf
        )
    }

    // ---- Installations ----

    fun installations(records: List<InstallRecordView>, theme: String, layout: String = "sidebar", csrf: String = ""): String {
        val sb = StringBuilder()
        sb.append("<h1>Installations</h1>\n")
        sb.append("""<p class="sub">Install progress records, running and newest first, exactly as the install paths reported them.</p>""")
        sb.append("\n")
        if (records.isEmpty()) {
            sb.append("""<div class="empty">No installs have been recorded on this phone.</div>""")
        } else {
            for (r in records) {
                sb.append("""<div class="form-card">""")
                sb.append("<h3>").append(Html.esc(r.label)).append("</h3>\n")
                sb.append("""<div class="kv"><span class="k">Kind</span><span class="v">""")
                    .append(Html.esc(r.kind)).append("</span></div>\n")
                sb.append("""<div class="kv"><span class="k">Status</span><span class="v">""")
                    .append(Html.esc(r.status)).append("</span></div>\n")
                if (r.percent != null) {
                    sb.append(bar(r.percent.toDouble(), ""))
                    sb.append(caption("${r.percent}%"))
                }
                for (stage in r.stages) {
                    sb.append("""<div class="stage"><span class="sname">""")
                        .append(Html.esc(stage.name))
                        .append("""</span><span class="badge """)
                        .append(statusClass(stage.status)).append("\">")
                        .append(Html.esc(stage.status)).append("</span>")
                    if (stage.percent != null) {
                        sb.append("""<span class="spct">""")
                            .append(stage.percent).append("%</span>")
                    }
                    sb.append("</div>\n")
                }
                if (r.failure != null) {
                    sb.append("""<div class="error">""")
                        .append(Html.esc(r.failure)).append("</div>\n")
                }
                sb.append("</div>\n")
            }
        }
        return shell(
            "Installations", theme, "installations", authed = true,
            body = sb.toString(), layout = layout, csrf = csrf
        )
    }

    // ---- Updates ----

    fun updates(
        run: UpdateRunView?,
        running: Boolean,
        theme: String,
        layout: String = "sidebar",
        notice: String? = null,
        csrf: String = ""
    ): String {
        val sb = StringBuilder()
        sb.append("<h1>Updates</h1>\n")
        sb.append("""<p class="sub">Run the update all walk: add ons against their candidates, runtimes against their recorded sources, git deployments against their upstream heads.</p>""")
        sb.append("\n").append(noticeHtml(notice))
        if (running) {
            sb.append("""<div class="notice">An update all run is in progress. Its results land here when it finishes.</div>""")
            sb.append("\n")
        } else {
            sb.append(
                """<form method="post" action="/updates/run">${csrfField(csrf)}<button type="submit" class="primary" style="width:auto;padding:12px 26px">Run update all</button></form>"""
            )
            sb.append("\n")
        }
        sb.append("""<h2 class="section">Most recent run</h2>""").append("\n")
        if (run == null) {
            sb.append("""<div class="empty">No update all run has completed through the dashboard yet.</div>""")
        } else {
            sb.append("""<p class="sub">Started """)
                .append(Html.esc(formatTime(run.startedAt)))
                .append(", finished ")
                .append(Html.esc(formatTime(run.finishedAt)))
                .append(".</p>\n")
            if (run.items.isEmpty()) {
                sb.append("""<div class="empty">The run walked nothing: nothing on this phone is updateable.</div>""")
            } else {
                sb.append("""<div class="table-wrap"><table>""")
                sb.append("\n<tr><th>Item</th><th>Kind</th><th>Outcome</th><th>Reason</th></tr>\n")
                for (item in run.items) {
                    val reason = listOf(item.reason, item.detail)
                        .filter { it.isNotEmpty() }.joinToString(" · ")
                    sb.append("<tr><td>").append(Html.esc(item.name))
                        .append("</td><td>").append(Html.esc(item.type))
                        .append("</td><td><span class=\"badge ")
                        .append(statusClass(item.outcome)).append("\">")
                        .append(Html.esc(item.outcome)).append("</span></td><td>")
                        .append(Html.esc(reason.ifEmpty { "none" }))
                        .append("</td></tr>\n")
                }
                sb.append("</table></div>")
            }
        }
        return shell("Updates", theme, "updates", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
    }

    // ---- MacroPads ----

    fun macros(
        macros: List<MacroView>,
        theme: String,
        layout: String = "sidebar",
        lastRun: MacroRunView? = null,
        csrf: String = ""
    ): String {
        val sb = StringBuilder()
        sb.append("<h1>MacroPads</h1>\n")
        sb.append("""<p class="sub">The macros defined on this phone. Defining and deleting stay on the signed job plane; here they run.</p>""")
        sb.append("\n")
        if (lastRun != null) {
            sb.append(noticeHtml(lastRun.message, lastRun.ran))
            if (lastRun.ran) {
                sb.append("""<p class="sub">Exit code """)
                    .append(lastRun.exitCode).append(".</p>\n")
                if (lastRun.tail.isNotEmpty()) {
                    sb.append("<pre>").append(Html.esc(lastRun.tail)).append("</pre>\n")
                }
            }
        }
        if (macros.isEmpty()) {
            sb.append("""<div class="empty">No macros defined on this phone.</div>""")
        } else {
            sb.append("""<div class="table-wrap"><table>""")
            sb.append("\n<tr><th>Macro</th><th>Icon</th><th>Actions</th></tr>\n")
            for (m in macros) {
                sb.append("<tr><td>").append(Html.esc(m.name))
                    .append("</td><td>").append(Html.esc(m.icon))
                    .append("</td><td>")
                    .append(
                        """<form method="post" action="/macros/run" class="inline-form">${csrfField(csrf)}<input type="hidden" name="name" value="${Html.esc(m.name)}"><button type="submit" class="mini-btn">Run</button></form>"""
                    )
                    .append("</td></tr>\n")
            }
            sb.append("</table></div>")
        }
        return shell("MacroPads", theme, "macros", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
    }

    // ---- Resources ----

    /** A big line chart for one series, or the honest
     * empty note when the sampler has under two points. */
    private fun chart(values: List<Double>, stroke: String): String {
        val points = MetricFormat.sparklinePoints(values, 300, 80)
        if (points.isEmpty()) {
            return """<svg class="chart" viewBox="0 0 300 80" preserveAspectRatio="none" aria-hidden="true"><line x1="0" y1="20" x2="300" y2="20" stroke="var(--border)" stroke-width="0.6"/><line x1="0" y1="40" x2="300" y2="40" stroke="var(--border)" stroke-width="0.6"/><line x1="0" y1="60" x2="300" y2="60" stroke="var(--border)" stroke-width="0.6"/><line x1="0" y1="79.4" x2="300" y2="79.4" stroke="var(--border)" stroke-width="0.8"/></svg><div class="metric-cap">No samples yet. The series builds in the background.</div>"""
        }
        return """<svg class="chart" viewBox="0 0 300 80" preserveAspectRatio="none" aria-hidden="true"><polyline points="$points" fill="none" stroke="$stroke" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/></svg>"""
    }

    fun resources(metrics: DeviceMetrics, theme: String, layout: String = "sidebar", csrf: String = ""): String {
        val sb = StringBuilder()
        sb.append("<h1>Resources</h1>\n")
        sb.append("""<p class="sub">This phone's load, sampled as its dashboard pages are viewed.</p>""")
        sb.append("\n")
        sb.append("""<div class="form-card"><h3>CPU load</h3>""")
        sb.append(
            """<div class="metric-value">""" +
                Html.esc(
                    metrics.cpuLoadPercent?.let { MetricFormat.oneDecimal(it) }
                        ?: "none yet"
                ) +
                """<span class="unit">%</span></div>"""
        )
        sb.append(chart(metrics.cpuSeries, "var(--gold)"))
        sb.append("</div>\n")
        sb.append("""<div class="form-card"><h3>Network download</h3>""")
        sb.append(
            """<div class="metric-value">""" +
                Html.esc(
                    metrics.networkDownBps?.let { MetricFormat.rate(it) }
                        ?: "none yet"
                ) + "</div>"
        )
        sb.append(chart(metrics.networkDownSeries, "var(--emerald)"))
        sb.append("</div>\n")
        sb.append("""<div class="form-card"><h3>Network upload</h3>""")
        sb.append(
            """<div class="metric-value">""" +
                Html.esc(
                    metrics.networkUpBps?.let { MetricFormat.rate(it) }
                        ?: "none yet"
                ) + "</div>"
        )
        sb.append(chart(metrics.networkUpSeries, "var(--amber)"))
        sb.append("</div>\n")
        sb.append("""<div class="form-card"><h3>Memory in use</h3>""")
        val memoryUsed = metrics.memoryUsedBytes
        val memoryTotal = metrics.memoryTotalBytes
        val memoryPct = if (memoryUsed != null && memoryTotal != null) {
            MetricFormat.percent(memoryUsed, memoryTotal)
        } else {
            null
        }
        sb.append(
            """<div class="metric-value">""" +
                Html.esc(
                    memoryPct?.let { MetricFormat.oneDecimal(it) } ?: "none yet"
                ) +
                """<span class="unit">%</span></div>"""
        )
        sb.append(chart(metrics.memorySeries, "var(--gold-soft)"))
        sb.append("</div>")
        return shell("Resources", theme, "resources", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
    }

    // ---- Storage ----

    fun storage(roots: List<StorageRoot>, theme: String, layout: String = "sidebar", csrf: String = ""): String {
        val sb = StringBuilder()
        sb.append("<h1>Storage</h1>\n")
        sb.append("""<p class="sub">Read only. The shared downloads folder and the deployment and agent roots, the same roots the spec storage explorer covers.</p>""")
        sb.append("\n")
        if (roots.isEmpty()) {
            sb.append("""<div class="empty">No storage roots are available.</div>""")
        } else {
            for (root in roots) {
                sb.append(
                    """<a class="btn-link ghost" href="/storage/""" +
                        Html.esc(root.key) + "\">" +
                        Html.esc(root.label) + "</a>"
                )
            }
        }
        return shell("Storage", theme, "storage", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
    }

    fun storageRoot(root: StorageRoot, entries: List<StorageEntry>, theme: String, layout: String = "sidebar", csrf: String = ""): String {
        val sb = StringBuilder()
        sb.append("<h1>").append(Html.esc(root.label)).append("</h1>\n")
        sb.append("""<p class="sub"><a href="/storage">All roots</a></p>""")
        sb.append("\n")
        if (entries.isEmpty()) {
            sb.append("""<div class="empty">This root is empty.</div>""")
        } else {
            sb.append("""<div class="table-wrap"><table>""")
            sb.append("\n<tr><th>Path</th><th>Kind</th><th>Size</th><th>Modified</th></tr>\n")
            for (e in entries) {
                sb.append("<tr><td>").append(Html.esc(e.path))
                    .append("</td><td>").append(if (e.isDir) "folder" else "file")
                    .append("</td><td>")
                    .append(if (e.isDir) "none" else MetricFormat.size(e.sizeBytes))
                    .append("</td><td>").append(Html.esc(formatTime(e.modifiedMs)))
                    .append("</td></tr>\n")
            }
            sb.append("</table></div>")
        }
        return shell("Storage", theme, "storage", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
    }

    // ---- Extension and Dock ----

    /** The Extension home on the web: the same server
     * experience the app's Extension screen carries, the
     * status summary, the services list, the status
     * widgets, and doors into the other sections. */
    fun extension(
        status: HostStatus,
        metrics: DeviceMetrics,
        deployments: List<DashboardDeployment>,
        theme: String,
        layout: String = "sidebar",
        csrf: String = ""
    ): String {
        fun numCard(label: String, value: Int): String =
            """<div class="card"><div class="label">${Html.esc(label)}</div><div class="num">$value</div></div>"""
        val sb = StringBuilder()
        sb.append("<h1>Extension</h1>\n")
        val lineParts = mutableListOf<String>()
        lineParts += Html.esc(metrics.model ?: status.deviceId)
        metrics.uptimeMs?.let { lineParts += "up " + MetricFormat.uptimeShort(it) }
        sb.append("""<p class="sub">${lineParts.joinToString(" · ")}</p>""")
        sb.append("\n")
        sb.append("""<section class="hero">""")
        sb.append("""<div class="hero-top"><span class="dot"></span><span class="hero-title">Your server is online</span></div>""")
        sb.append(
            """<p class="hero-sub">${status.deploymentsRunning} of ${status.deploymentsTotal} services running</p>"""
        )
        sb.append("""<a class="hero-link" href="/deployments">Manage services $ICON_ARROW</a>""")
        sb.append("</section>\n")
        sb.append("""<h2 class="section">Status</h2>""").append("\n")
        sb.append("""<div class="cards">""")
        sb.append(numCard("Deployments running", status.deploymentsRunning))
        sb.append(numCard("Deployments total", status.deploymentsTotal))
        sb.append(numCard("Jobs recorded", status.jobsTotal))
        sb.append(numCard("Add ons installed", status.addonsTotal))
        sb.append(numCard("Spec version", status.specVersion.toInt()))
        sb.append(
            """<div class="card"><div class="label">Device</div><div class="val">""" +
                Html.esc(status.deviceId) + "</div></div>"
        )
        sb.append("</div>\n")
        sb.append("""<h2 class="section">Services</h2>""").append("\n")
        if (deployments.isEmpty()) {
            sb.append("""<div class="empty">No deployments on this phone yet.</div>""")
        } else {
            sb.append("""<div class="table-wrap"><table>""")
            sb.append("\n<tr><th>Name</th><th>Status</th><th>Port</th></tr>\n")
            for (d in deployments) {
                sb.append("<tr><td>").append(Html.esc(d.name))
                    .append("</td><td><span class=\"badge ")
                    .append(statusClass(d.status)).append("\">")
                    .append(Html.esc(d.status)).append("</span></td><td>")
                    .append(if (d.port > 0) d.port.toString() else "none")
                    .append("</td></tr>\n")
            }
            sb.append("</table></div>")
        }
        sb.append("""<h2 class="section">Go to</h2>""").append("\n")
        for ((href, label) in listOf(
            "/logs" to "Logs", "/timeline" to "Timeline",
            "/storage" to "Storage", "/resources" to "Resources",
            "/addons" to "Add ons", "/registry" to "Registry",
            "/dock" to "Dock"
        )) {
            sb.append("""<a class="btn-link ghost" href="$href">$label</a>""")
        }
        return shell("Extension", theme, "extension", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
    }

    /** The Dock face: big type, glanceable, meant to stay
     * open on a screen. It reloads itself on a plain meta
     * refresh, the one reload mechanism a no JavaScript
     * dashboard has. */
    fun dock(
        status: HostStatus,
        metrics: DeviceMetrics,
        deployments: List<DashboardDeployment>,
        theme: String,
        layout: String = "sidebar",
        csrf: String = ""
    ): String {
        val running = deployments.filter { it.status == "running" }
        val items = if (running.isEmpty()) {
            """<li>No services running</li>"""
        } else {
            running.joinToString("\n") { d ->
                """<li>${Html.esc(d.name)}<span class="badge ok">running</span></li>"""
            }
        }
        val body = """<div class="dock-face">
<div class="dock-device">${Html.esc(metrics.model ?: status.deviceId)}</div>
<div class="dock-label">Services running</div>
<div class="dock-big">${status.deploymentsRunning} of ${status.deploymentsTotal}</div>
<div class="dock-label">Spec version</div>
<div class="dock-big">${status.specVersion}</div>
<div class="dock-label">Running deployments</div>
<ul class="dock-list">
$items
</ul>
</div>"""
        return shell(
            "Dock", theme, "extension", authed = true, body = body,
            headExtra = """<meta http-equiv="refresh" content="30">""",
            layout = layout, csrf = csrf
        )
    }

    // ---- Settings ----

    /** Settings: the theme choice, the dashboard password
     * change through the existing chain (the server
     * verifies the current password and stores only the new
     * chain output), and the live sessions with sign out
     * everywhere else. */
    fun settings(
        theme: String,
        layout: String = "sidebar",
        sessions: List<SessionView>,
        notice: String? = null,
        noticeOk: Boolean = true,
        widgets: List<String>? = null,
        appVersion: String = "",
        specVersion: Long = 0,
        csrf: String = ""
    ): String {
        val sb = StringBuilder()
        sb.append("<h1>Settings</h1>\n")
        sb.append(noticeHtml(notice, noticeOk))
        sb.append("""<h2 class="section">Appearance</h2>""").append("\n")
        sb.append(
            """<div class="form-card"><p class="sub" style="margin-bottom:10px">Color theme: """ +
                Html.esc(theme) + ". Layout: " + Html.esc(layout) +
                ". Both are kept in the dashboard's own record on this phone, so every browser sees the same look.</p>"
        )
        for ((name, label) in listOf(
            "dark" to "Dark", "light" to "Light",
            "oled" to "OLED black", "midnight" to "Midnight"
        )) {
            sb.append(
                """<form method="post" action="/theme" class="inline-form"><input type="hidden" name="theme" value="$name"><button type="submit" class="mini-btn">$label</button></form>"""
            )
        }
        sb.append(
            """<form method="post" action="/settings/layout" class="inline-form">${csrfField(csrf)}<input type="hidden" name="layout" value="sidebar"><button type="submit" class="mini-btn">Sidebar layout</button></form>"""
        )
        sb.append(
            """<form method="post" action="/settings/layout" class="inline-form">${csrfField(csrf)}<input type="hidden" name="layout" value="topbar"><button type="submit" class="mini-btn">Top bar layout</button></form>"""
        )
        sb.append("</div>\n")
        sb.append("""<h2 class="section">Overview widgets</h2>""").append("\n")
        sb.append("""<div class="form-card"><form method="post" action="/settings/widgets">""")
        sb.append(csrfField(csrf))
        val widgetLabels = listOf(
            "cpu" to "CPU load", "temperature" to "Temperature",
            "network" to "Network", "battery" to "Battery",
            "memory" to "Memory in use", "storage" to "Storage in use"
        )
        for ((key, label) in widgetLabels) {
            val checked = if (widgets == null || key in widgets) {
                " checked"
            } else {
                ""
            }
            sb.append(
                """<label class="check-row"><input type="checkbox" name="widget" value="$key"$checked>""" +
                    Html.esc(label) + "</label>"
            )
        }
        sb.append(
            """<button type="submit" class="primary" style="width:auto;padding:11px 24px;margin-top:8px">Save widgets</button></form>""" +
                """<p class="note">A card also needs its reading: switching a card on here never invents a value the phone does not carry.</p></div>"""
        )
        sb.append("""<h2 class="section">About</h2>""").append("\n")
        sb.append("""<div class="form-card">""")
        sb.append("""<div class="kv"><span class="k">App version</span><span class="v">""")
            .append(Html.esc(appVersion.ifEmpty { "unknown" }))
            .append("</span></div>\n")
        sb.append("""<div class="kv"><span class="k">Spec version</span><span class="v">""")
            .append(specVersion).append("</span></div>")
        sb.append("</div>\n")
        sb.append("""<h2 class="section">Dashboard password</h2>""").append("\n")
        sb.append(
            """<div class="form-card"><form method="post" action="/settings/password">""" +
                csrfField(csrf) +
                """<label for="cur">Current password</label>""" +
                """<input type="password" id="cur" name="current" autocomplete="current-password" required>""" +
                """<label for="new">New password</label>""" +
                """<input type="password" id="new" name="new" autocomplete="new-password" required>""" +
                """<button type="submit" class="primary">Change password</button></form>""" +
                """<p class="note">The new password runs through the same hashing and encoding chain as the first one; only the chain output is kept. This session stays signed in.</p></div>"""
        )
        sb.append("""<h2 class="section">Sessions</h2>""").append("\n")
        if (sessions.isEmpty()) {
            sb.append("""<div class="empty">No live sessions.</div>""")
        } else {
            sb.append("""<div class="table-wrap"><table>""")
            sb.append("\n<tr><th>Signed in</th><th>Expires</th><th></th></tr>\n")
            for (s in sessions) {
                sb.append("<tr><td>").append(Html.esc(formatTime(s.createdAt)))
                    .append("</td><td>").append(Html.esc(formatTime(s.expiresAt)))
                    .append("</td><td>")
                    .append(if (s.current) "this session" else "")
                    .append("</td></tr>\n")
            }
            sb.append("</table></div>\n")
            if (sessions.size > 1) {
                sb.append(
                    """<form method="post" action="/settings/signout-others" style="margin-top:12px">${csrfField(csrf)}<button type="submit" class="primary" style="width:auto;padding:12px 26px">Sign out everywhere else</button></form>"""
                )
            }
        }
        return shell("Settings", theme, "settings", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
    }

    // ---- Databases ----

    /** The Databases list: every database file the scan
     * found, with its size and what owns it. Read only:
     * nothing on this page writes anywhere. */
    fun databases(
        files: List<DatabaseFileView>,
        theme: String,
        layout: String = "sidebar",
        csrf: String = ""
    ): String {
        val sb = StringBuilder()
        sb.append("<h1>Databases</h1>\n")
        sb.append("""<p class="sub">SQLite databases in the deployment workdirs and the app files roots, opened read only. Nothing in this section can change a database.</p>""")
        sb.append("\n")
        if (files.isEmpty()) {
            sb.append("""<div class="empty">No database files found in the places this section scans.</div>""")
        } else {
            sb.append("""<div class="table-wrap"><table>""")
            sb.append("\n<tr><th>Database</th><th>Owner</th><th>Size</th><th></th></tr>\n")
            for (f in files) {
                val href = "/databases/view?root=" + encQuery(f.rootKey) +
                    "&path=" + encQuery(f.path)
                sb.append("<tr><td>").append(Html.esc(f.path))
                    .append("</td><td>").append(Html.esc(f.ownerLabel))
                    .append("</td><td>").append(MetricFormat.size(f.sizeBytes))
                    .append("</td><td>")
                    .append("""<a class="mini-btn" href="$href">Open</a>""")
                    .append("</td></tr>\n")
            }
            sb.append("</table></div>")
        }
        return shell("Databases", theme, "databases", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
    }

    /** One database open: its tables, one table's rows a
     * page at a time, and the guarded query box with its
     * result or its refusal. */
    fun databaseDetail(
        file: DatabaseFileView,
        tables: List<String>?,
        selectedTable: String?,
        rows: DatabaseRowsView?,
        queryResult: DatabaseQueryResult?,
        queryText: String,
        theme: String,
        layout: String = "sidebar",
        csrf: String = ""
    ): String {
        val sb = StringBuilder()
        sb.append("<h1>").append(Html.esc(file.path)).append("</h1>\n")
        sb.append("""<p class="sub">""")
            .append(Html.esc(file.ownerLabel)).append(" · ")
            .append(MetricFormat.size(file.sizeBytes))
            .append(""". <a href="/databases">All databases</a></p>""")
        sb.append("\n")
        if (tables == null) {
            sb.append("""<div class="empty">This file could not be opened as a database.</div>""")
            return shell("Database", theme, "databases", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
        }
        sb.append("""<h2 class="section">Tables</h2>""").append("\n")
        if (tables.isEmpty()) {
            sb.append("""<div class="empty">This database has no user tables.</div>""")
        } else {
            for (t in tables) {
                val href = "/databases/view?root=" + encQuery(file.rootKey) +
                    "&path=" + encQuery(file.path) +
                    "&table=" + encQuery(t)
                sb.append("""<a class="btn-link ghost" href="$href">""")
                    .append(Html.esc(t)).append("</a>")
            }
        }
        if (selectedTable != null && rows != null) {
            sb.append("""<h2 class="section">""")
                .append(Html.esc(selectedTable)).append("</h2>\n")
            sb.append(rowsTable(rows))
            val base = "/databases/view?root=" + encQuery(file.rootKey) +
                "&path=" + encQuery(file.path) +
                "&table=" + encQuery(selectedTable)
            sb.append("""<div class="pager">""")
            if (rows.page > 0) {
                sb.append("""<a class="mini-btn" href="$base&page=${rows.page - 1}">Newer</a>""")
            }
            sb.append("<span>Page ").append(rows.page + 1).append("</span>")
            if (rows.hasMore) {
                sb.append("""<a class="mini-btn" href="$base&page=${rows.page + 1}">Older</a>""")
            }
            sb.append("</div>\n")
        }
        sb.append("""<h2 class="section">Query</h2>""").append("\n")
        sb.append(
            """<div class="form-card"><form method="post" action="/databases/query">""" +
                csrfField(csrf) +
                """<input type="hidden" name="root" value="${Html.esc(file.rootKey)}">""" +
                """<input type="hidden" name="path" value="${Html.esc(file.path)}">""" +
                """<label for="q">One SELECT statement</label>""" +
                """<textarea class="query" id="q" name="sql">""" +
                Html.esc(queryText) + "</textarea>" +
                """<button type="submit" class="primary" style="width:auto;padding:11px 24px">Run query</button></form>""" +
                """<p class="note">Read only: a single SELECT, nothing else, and the database itself is opened read only behind it.</p></div>"""
        )
        if (queryResult != null) {
            if (queryResult.error != null) {
                sb.append("""<div class="notice bad">""")
                    .append(Html.esc(queryResult.error)).append("</div>\n")
            } else if (queryResult.view != null) {
                sb.append(rowsTable(queryResult.view))
                if (queryResult.view.hasMore) {
                    sb.append(
                        """<p class="note">More rows exist; the result is capped here.</p>"""
                    )
                }
            }
        }
        return shell("Database", theme, "databases", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
    }

    /** One rows view as a table: every column name and
     * every cell escaped; the reader has already named
     * nulls and blobs as what they are. */
    private fun rowsTable(view: DatabaseRowsView): String {
        if (view.columns.isEmpty()) {
            return """<div class="empty">The statement returned no columns.</div>"""
        }
        val sb = StringBuilder()
        sb.append("""<div class="table-wrap"><table>""")
        sb.append("\n<tr>")
        for (c in view.columns) {
            sb.append("<th>").append(Html.esc(c)).append("</th>")
        }
        sb.append("</tr>\n")
        if (view.rows.isEmpty()) {
            sb.append("<tr><td colspan=\"").append(view.columns.size)
                .append("\">No rows.</td></tr>\n")
        } else {
            for (row in view.rows) {
                sb.append("<tr>")
                for (cell in row) {
                    sb.append("<td>").append(Html.esc(cell)).append("</td>")
                }
                sb.append("</tr>\n")
            }
        }
        sb.append("</table></div>\n")
        return sb.toString()
    }

    /** A query parameter value, percent encoded for the
     * few characters a root key or a path can carry that a
     * URL cannot. */
    private fun encQuery(value: String): String {
        val sb = StringBuilder()
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt().toChar()
            if (c.isLetterOrDigit() || c in "-._~:") {
                sb.append(c)
            } else {
                sb.append('%').append(String.format("%02X", b.toInt() and 0xFF))
            }
        }
        return sb.toString()
    }

    // ---- Domains ----

    /** The Domains page: the tunnel as the stores carry
     * it, this dashboard's own local address, and every
     * deployment address from its slug. Read only, with the
     * one plain line about where DNS records come from. */
    fun domains(
        view: DomainsView,
        theme: String,
        layout: String = "sidebar",
        csrf: String = ""
    ): String {
        val sb = StringBuilder()
        sb.append("<h1>Domains</h1>\n")
        sb.append("""<p class="sub">The addresses this phone answers to, as its own stores carry them.</p>""")
        sb.append("\n")
        sb.append("""<div class="form-card">""")
        sb.append("""<div class="kv"><span class="k">Tunnel</span><span class="v">""")
            .append(Html.esc(view.tunnelHostname.ifEmpty { "none" }))
            .append("</span></div>\n")
        sb.append("""<div class="kv"><span class="k">Tunnel state</span><span class="v">""")
            .append(Html.esc(view.tunnelState.ifEmpty { "unknown" }))
            .append("</span></div>\n")
        sb.append("""<div class="kv"><span class="k">This dashboard</span><span class="v">""")
            .append(Html.esc(view.dashboardAddress))
            .append(" on this phone</span></div>")
        sb.append("</div>\n")
        sb.append("""<h2 class="section">Deployment addresses</h2>""").append("\n")
        if (view.entries.isEmpty()) {
            sb.append("""<div class="empty">No deployment carries an address yet. Addresses are assigned by the deployment engine when a deployment is created.</div>""")
        } else {
            sb.append("""<div class="table-wrap"><table>""")
            sb.append("\n<tr><th>Deployment</th><th>Address</th><th>Status</th></tr>\n")
            for (e in view.entries) {
                sb.append("<tr><td>").append(Html.esc(e.name))
                    .append("</td><td>").append(Html.esc(e.address))
                    .append("</td><td><span class=\"badge ")
                    .append(statusClass(e.status)).append("\">")
                    .append(Html.esc(e.status)).append("</span></td></tr>\n")
            }
            sb.append("</table></div>\n")
        }
        sb.append(
            """<p class="note">DNS records are created by the publisher off the phone. This page never creates or changes a DNS record.</p>"""
        )
        return shell("Domains", theme, "domains", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
    }

    fun logs(blocks: List<DeploymentLogBlock>, actionLines: List<String>, theme: String, layout: String = "sidebar", csrf: String = ""): String {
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
        return shell("Logs", theme, "logs", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
    }

    fun timeline(events: List<TimelineEvent>, theme: String, layout: String = "sidebar", csrf: String = ""): String {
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
        return shell("Timeline", theme, "timeline", authed = true, body = body, layout = layout, csrf = csrf)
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
    fun terminal(view: TerminalView, theme: String, layout: String = "sidebar", csrf: String = ""): String {
        val sb = StringBuilder()
        sb.append("<h1>Terminal</h1>\n")
        sb.append(
            """<p class="sub">A shell in this phone's Linux layer, open """ +
                """for this sign in. It closes after 15 minutes idle, """ +
                """when you sign out, or when the dashboard stops.</p>"""
        ).append("\n")
        // The connection controls: this session's shell
        // state, and the one action that state allows.
        sb.append("""<div class="form-card">""")
        sb.append("""<div class="kv"><span class="k">Shell</span><span class="v">""")
            .append(if (view.running) "Connected" else "Not connected")
            .append("</span></div>\n")
        if (view.running) {
            sb.append(
                """<form method="post" action="/terminal/disconnect" style="margin-top:10px">${csrfField(csrf)}<button type="submit" class="mini-btn danger">Disconnect</button></form>"""
            )
        } else {
            sb.append(
                """<form method="post" action="/terminal/connect" style="margin-top:10px">${csrfField(csrf)}<button type="submit" class="mini-btn">Connect</button></form>"""
            )
        }
        sb.append("</div>\n")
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
                    csrfField(csrf) +
                    """<input type="text" name="command" autocomplete="off" """ +
                    """maxlength="${SessionTerminals.MAX_COMMAND_CHARS}" """ +
                    """aria-label="Command">""" +
                    """<button type="submit" class="primary">Run</button></form>"""
            ).append("\n")
        }
        return shell("Terminal", theme, "terminal", authed = true, body = sb.toString(), layout = layout, csrf = csrf)
    }

    /** The live console (dashboard web app build): one
     * console surface in the page, the way the reference
     * terminal reads. The transcript sits in one black
     * surface that streams through the poll endpoint, and
     * the console surface itself is the input: clicking or
     * tapping it focuses typing, the line being typed
     * renders inside the surface at the shell prompt with
     * a block cursor, and finished lines go to the shell
     * as keystrokes while output arrives on its own. There
     * is no command form, no transcript box, and no visible
     * typing box anywhere: a visually hidden input holds
     * focus and captures keys (the road that raises the
     * keyboard on a phone), and the typed text shows only
     * inside the console. The bar above carries the
     * connected state and the one action that state
     * allows. [offset] is the transcript offset the page
     * starts polling from, so the first poll continues
     * exactly where this render ends. The older [terminal]
     * page stays as the plain form fallback the terminal
     * posts still answer. */
    fun terminalLive(
        view: TerminalView,
        theme: String,
        layout: String = "sidebar",
        csrf: String = "",
        offset: Int = 0
    ): String {
        val sb = StringBuilder()
        sb.append("<h1>Terminal</h1>\n")
        sb.append(
            """<p class="sub">A live shell in this phone's Linux layer, open """ +
                """for this sign in. Type into the console itself and """ +
                """watch it answer. It closes after 15 minutes idle, """ +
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
        val stateLabel = if (view.running) {
            "Connected to the phone shell"
        } else {
            "Not connected"
        }
        val stateClass = if (view.running) "console-state on" else "console-state"
        val connectDisplay = if (view.running) " style=\"display:none\"" else ""
        val disconnectDisplay = if (view.running) "" else " style=\"display:none\""
        val inputDisabled = if (view.running) "" else " disabled"
        sb.append("""<div class="console">""").append("\n")
        sb.append("""<div class="console-bar">""")
            .append("""<span class="$stateClass" id="term-state"><span class="cdot"></span>""")
            .append("""<span id="term-state-label">""").append(Html.esc(stateLabel))
            .append("</span></span>")
            .append("""<span style="margin-left:auto">""")
            .append("""<button type="button" class="mini-btn" id="term-connect"$connectDisplay>Connect</button>""")
            .append("""<button type="button" class="mini-btn danger" id="term-disconnect"$disconnectDisplay>Disconnect</button>""")
            .append("</span></div>\n")
        sb.append("""<pre class="console-out" id="term-out" data-offset="$offset" data-running="${if (view.running) "1" else "0"}"><span id="term-text">""")
            .append(Html.esc(view.transcript)).append("""</span><span id="term-line"></span></pre>""").append("\n")
        sb.append("""<input type="text" id="term-input" class="console-keys" autocomplete="off" autocapitalize="off" spellcheck="false" aria-label="Console input"$inputDisabled>""")
            .append("\n")
        sb.append("</div>\n")
        return shell(
            "Terminal", theme, "terminal", authed = true,
            body = sb.toString(), layout = layout, csrf = csrf
        )
    }

    /** The plain failure page: a rendering or store failure
     * answers this, never a stack trace and never another
     * page's wording borrowed. */
    fun error(theme: String, layout: String = "sidebar"): String {
        val body = """<h1>Something failed</h1>
<p class="sub">The dashboard hit a failure while building this page. The failure is recorded in the phone's heartbeat log.</p>"""
        return shell("Error", theme, "", authed = false, body = body, layout = layout)
    }

    fun notFound(
        theme: String,
        authed: Boolean,
        layout: String = "sidebar",
        csrf: String = ""
    ): String {
        val body = """<h1>Not found</h1>
<p class="sub">There is no page at this address on the dashboard.</p>"""
        return shell(
            "Not found", theme, "", authed = authed, body = body,
            layout = layout, csrf = csrf
        )
    }

    /** The refusal page for a post that failed the CSRF or
     * Origin checks: plain wording, no store data, and the
     * unsigned frame, so the page itself carries no form a
     * refused request could ride. The action the post asked
     * for never ran. */
    fun forbidden(theme: String, layout: String = "sidebar"): String {
        val body = """<div class="center"><div class="panel">
<div class="lock">$ICON_LOCK</div>
<h1>Request refused</h1>
<p>This request did not carry the proof the dashboard requires, so nothing was done. Open the dashboard afresh and try again from the page itself.</p>
</div></div>"""
        return shell("Refused", theme, "", authed = false, body = body, layout = layout)
    }

    /** The sign in page as it answers during a rate limit
     * cooling delay: the refusal and when to try again, and
     * no form, so a cooling source cannot keep guessing. */
    fun tooManyAttempts(theme: String, retryAfterSeconds: Long, layout: String = "sidebar"): String {
        val body = """<div class="center"><div class="panel">
<div class="lock">$ICON_LOCK</div>
<h1>Too many attempts</h1>
<p>Sign in is paused for this source after repeated failures. Try again in about $retryAfterSeconds seconds.</p>
</div></div>"""
        return shell("Sign in", theme, "", authed = false, body = body, layout = layout)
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
        status == "running" || status == "connected" -> "ok"
        status.contains("crash") || status.contains("error") ||
            status.contains("fail") -> "bad"
        status.contains("start") || status.contains("restart") -> "warn"
        else -> "dim"
    }
}
