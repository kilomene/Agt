package com.novainc.agt.dashboard

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Collections

/**
 * The dashboard's web server (deploy platform, item 15):
 * a plain socket HTTP server inside the app, bound to
 * loopback on [port] (AgtConfig.DASHBOARD_PORT in
 * production). The tunnel is what makes it reachable from
 * outside: it routes the dashboard's subdomain to this
 * port, the same way it routes every deployment's slug to
 * that deployment's port. The server itself never binds a
 * public interface.
 *
 * Plain sockets, no new dependencies, the LoadBalancer's
 * in tree pattern: a daemon accept thread, one daemon
 * thread per connection, and a stop that closes the
 * listener and every in flight socket. Pages are rendered
 * by DashboardPages from the DashboardData seam; this class
 * owns only the HTTP, the password gate, sessions and the
 * sign in rate limit.
 *
 * The terminal page (item 24) rides the same gate as every
 * other page and works through the DashboardTerminal seam,
 * keyed by the live session's token hash: signing out
 * closes that session's shell with the session, and
 * stopping the server closes every shell it holds.
 *
 * The gate, in order, for every request:
 * 1. No password set (DashboardStore.passwordRecord is
 *    null): every page is refused with the locked notice.
 *    There is no default password and no open mode.
 * 2. Password set, no live session: everything except the
 *    sign in page, the sign in post and the theme post
 *    redirects to the sign in page.
 * 3. Live session: the pages render.
 *
 * Sessions: a successful sign in mints a random token
 * (PasswordChain.newSessionToken). Only its SHA-256 hex is
 * stored, with an expiry; the token rides a cookie with
 * HttpOnly and SameSite=Strict. Sign out destroys the
 * stored session, so the cookie dies with it.
 *
 * Rate limiting: failed sign ins count per source address
 * in memory. At [maxFailures] consecutive failures the
 * source cools down for [cooldownMs]: during the delay its
 * sign in posts answer 429, even a correct password, so a
 * guessing source cannot ride out the limit by waiting for
 * the counter to be checked less often. A success clears
 * the source's count.
 *
 * The theme post is the one state change allowed without a
 * session: it flips only the theme field of the settings
 * record, and the theme switch sits on every page,
 * including the sign in and locked pages, by the owner's
 * item 16 wording (switchable from every page). It reads
 * and writes nothing else.
 *
 * Failure isolation: a connection that fails (a malformed
 * request, a store that throws, a rendering bug) answers
 * 500 for that request and is logged; the accept loop and
 * the app around it are untouched.
 */
class DashboardServer(
    private val store: DashboardStore,
    private val data: DashboardData,
    private val terminal: DashboardTerminal,
    private val actions: DashboardActions = NoopDashboardActions,
    val port: Int = DEFAULT_PORT,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val random: SecureRandom = SecureRandom(),
    private val sessionTtlMs: Long = SESSION_TTL_MS,
    private val maxFailures: Int = MAX_SIGN_IN_FAILURES,
    private val cooldownMs: Long = SIGN_IN_COOLDOWN_MS,
    private val log: (String) -> Unit = {}
) {
    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    private val active: MutableSet<Socket> =
        Collections.synchronizedSet(HashSet())

    val isListening: Boolean
        get() = server?.isClosed == false

    /** The port actually bound: the configured port, or the
     * ephemeral port the OS chose when built on port 0 (the
     * tests). */
    val localPort: Int
        get() = server?.localPort ?: port

    /** Bind and start accepting. False, with the reason
     * logged, when the port cannot be bound: the server
     * stays down and the failure never reaches the caller
     * as an exception. */
    @Synchronized
    fun start(): Boolean {
        if (isListening) return true
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress("127.0.0.1", port))
        } catch (e: Exception) {
            try { socket.close() } catch (ignored: Exception) { }
            log("dashboard server could not listen on port $port: ${e.message}")
            return false
        }
        server = socket
        val thread = Thread({ acceptLoop(socket) }, "agt-dashboard")
        thread.isDaemon = true
        acceptThread = thread
        thread.start()
        return true
    }

    /** Stop listening, drop every in flight connection and
     * close every terminal shell: a shell belongs to the
     * dashboard, so none outlives its server. */
    @Synchronized
    fun stop() {
        try { terminal.closeAll() } catch (e: Exception) { }
        val socket = server
        server = null
        acceptThread = null
        if (socket != null) {
            try { socket.close() } catch (ignored: Exception) { }
        }
        val open = synchronized(active) { active.toList() }
        for (s in open) {
            try { s.close() } catch (ignored: Exception) { }
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (e: Exception) {
                if (socket.isClosed) return
                continue
            }
            val thread = Thread({ serve(client) }, "agt-dashboard-conn")
            thread.isDaemon = true
            thread.start()
        }
    }

    // ---- request handling ----

    private class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val form: Map<String, String>,
        val query: Map<String, String> = emptyMap(),
        /** Every value per form key, for the fields a form
         * may legitimately repeat (the Settings widget
         * checkboxes). [form] keeps the last value per key,
         * as every existing reader expects. */
        val formValues: Map<String, List<String>> = emptyMap()
    ) {
        fun cookie(name: String): String? {
            val header = headers["cookie"] ?: return null
            for (part in header.split(';')) {
                val kv = part.trim().split('=', limit = 2)
                if (kv.size == 2 && kv[0] == name) return kv[1]
            }
            return null
        }
    }

    private class Response(
        val status: Int,
        val body: String,
        val headers: Map<String, String> = emptyMap()
    )

    private fun serve(client: Socket) {
        active += client
        try {
            client.soTimeout = SOCKET_TIMEOUT_MS
            val request = readRequest(client.getInputStream()) ?: return
            val response = try {
                route(request, client.inetAddress?.hostAddress ?: "unknown")
            } catch (e: Exception) {
                log("dashboard request failed: ${e.message}")
                Response(500, DashboardPages.error(store.theme(), pageLayout()))
            }
            writeResponse(client, response)
        } catch (e: Exception) {
            // A dead or malformed connection ends quietly:
            // there is nobody left to answer.
        } finally {
            try { client.close() } catch (ignored: Exception) { }
            active -= client
        }
    }

    /** Read one request: the request line, the headers and,
     * when a content length says so, the body, parsed as a
     * form when the content type is the form encoding.
     * Anything over the caps, or a request line that does
     * not parse, answers null and the connection closes. */
    private fun readRequest(input: InputStream): Request? {
        val buffered = BufferedInputStream(input)
        val requestLine = readLine(buffered, MAX_LINE_BYTES) ?: return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val target = parts[1]
        val headers = HashMap<String, String>()
        var headerBytes = 0
        while (true) {
            val line = readLine(buffered, MAX_LINE_BYTES) ?: return null
            if (line.isEmpty()) break
            headerBytes += line.length
            if (headerBytes > MAX_HEADER_BYTES) return null
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers[line.substring(0, colon).trim().lowercase()] =
                line.substring(colon + 1).trim()
        }
        var form = emptyMap<String, String>()
        var formValues = emptyMap<String, List<String>>()
        if (method == "POST") {
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            if (length < 0 || length > MAX_BODY_BYTES) return null
            if (length > 0) {
                val body = ByteArray(length)
                var read = 0
                while (read < length) {
                    val n = buffered.read(body, read, length - read)
                    if (n < 0) return null
                    read += n
                }
                val type = headers["content-type"] ?: ""
                if (type.startsWith("application/x-www-form-urlencoded")) {
                    val text = String(body, Charsets.UTF_8)
                    form = parseForm(text)
                    formValues = parseFormValues(text)
                }
            }
        }
        val path = target.substringBefore('?').ifEmpty { "/" }
        val query = parseForm(target.substringAfter('?', ""))
        return Request(method, path, headers, form, query, formValues)
    }

    /** The multi value form parse: every value a key
     * carries, in body order. */
    private fun parseFormValues(body: String): Map<String, List<String>> {
        val out = LinkedHashMap<String, MutableList<String>>()
        for (pair in body.split('&')) {
            if (pair.isEmpty()) continue
            val kv = pair.split('=', limit = 2)
            val key = java.net.URLDecoder.decode(kv[0], "UTF-8")
            val value = if (kv.size == 2) {
                java.net.URLDecoder.decode(kv[1], "UTF-8")
            } else {
                ""
            }
            out.getOrPut(key) { mutableListOf() } += value
        }
        return out
    }

    /** One CRLF (or bare LF) terminated line, capped. */
    private fun readLine(input: InputStream, cap: Int): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                out.write(b)
                if (out.size() > cap) return null
            }
        }
        return out.toString("UTF-8")
    }

    private fun parseForm(body: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (pair in body.split('&')) {
            if (pair.isEmpty()) continue
            val kv = pair.split('=', limit = 2)
            val key = URLDecoder.decode(kv[0], "UTF-8")
            val value = if (kv.size == 2) URLDecoder.decode(kv[1], "UTF-8") else ""
            out[key] = value
        }
        return out
    }

    private fun writeResponse(client: Socket, response: Response) {
        val body = response.body.toByteArray(Charsets.UTF_8)
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(response.status).append(' ')
            .append(reasonFor(response.status)).append("\r\n")
        head.append("Content-Type: text/html; charset=utf-8\r\n")
        head.append("Content-Length: ").append(body.size).append("\r\n")
        head.append("Connection: close\r\n")
        head.append("X-Content-Type-Options: nosniff\r\n")
        for ((k, v) in response.headers) {
            head.append(k).append(": ").append(v).append("\r\n")
        }
        head.append("\r\n")
        val out = client.getOutputStream()
        out.write(head.toString().toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    private fun reasonFor(status: Int): String = when (status) {
        200 -> "OK"
        303 -> "See Other"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        429 -> "Too Many Requests"
        else -> "Internal Server Error"
    }

    // ---- routing ----

    private fun route(request: Request, source: String): Response {
        val theme = store.theme()
        // The theme switch sits on every page, so its post is
        // answered in every gate state (see the class doc).
        if (request.method == "POST" && request.path == "/theme") {
            request.form["theme"]?.let { store.setTheme(it) }
            return redirect(request.headers["referer"]?.let { localPath(it) } ?: "/")
        }
        val record = store.passwordRecord()
            ?: return Response(403, DashboardPages.locked(theme, pageLayout()))
        return when (request.method) {
            "GET" -> routeGet(request, theme)
            "POST" -> routePost(request, theme, source)
            else -> Response(405, DashboardPages.notFound(theme, authed = false, layout = pageLayout()))
        }
    }

    /** The path of a same host referer, so the theme post
     * returns the owner to the page they switched from; any
     * other referer (another host, a full URL that does not
     * parse as a local path) falls back to the home page. */
    private fun localPath(referer: String): String? {
        val afterHost = if (referer.contains("://")) {
            referer.substringAfter("://").substringAfter('/', "")
        } else {
            referer
        }
        val path = afterHost.substringBefore('?')
        val candidate = if (path.startsWith("/")) path else "/$path"
        return candidate.takeIf { it in KNOWN_PATHS }
    }

    private fun routeGet(request: Request, theme: String): Response {
        val session = currentSession(request)
        val authed = session != null
        return when (request.path) {
            "/signin" -> if (authed) {
                redirect("/")
            } else {
                Response(200, DashboardPages.signIn(theme, null, pageLayout()))
            }
            "/" -> if (authed) {
                Response(
                    200,
                    DashboardPages.home(
                        data.hostStatus(), data.deviceMetrics(), theme,
                        pageLayout(),
                        widgets = store.overviewWidgets()?.toSet(),
                        connections = data.connections()
                    )
                )
            } else {
                redirect("/signin")
            }
            "/deployments" -> if (authed) {
                deploymentsPage(theme, null, true)
            } else {
                redirect("/signin")
            }
            "/deployments/new" -> if (authed) {
                newDeploymentPage(theme, null, true)
            } else {
                redirect("/signin")
            }
            "/logs" -> if (authed) {
                Response(
                    200,
                    DashboardPages.logs(
                        data.deploymentLogs(), data.actionLog(), theme,
                        pageLayout()
                    )
                )
            } else {
                redirect("/signin")
            }
            "/timeline" -> if (authed) {
                Response(200, DashboardPages.timeline(data.timeline(), theme, pageLayout()))
            } else {
                redirect("/signin")
            }
            "/terminal" -> if (session != null) {
                Response(
                    200,
                    DashboardPages.terminal(
                        terminal.view(session.tokenHash), theme, pageLayout()
                    )
                )
            } else {
                redirect("/signin")
            }
            "/databases" -> if (authed) {
                Response(
                    200,
                    DashboardPages.databases(data.databases(), theme, pageLayout())
                )
            } else {
                redirect("/signin")
            }
            "/databases/view" -> if (authed) {
                databaseDetailPage(request, theme, null, "")
            } else {
                redirect("/signin")
            }
            "/domains" -> if (authed) {
                Response(
                    200,
                    DashboardPages.domains(data.domains(), theme, pageLayout())
                )
            } else {
                redirect("/signin")
            }
            "/addons" -> if (authed) {
                addonsPage(theme, null, true)
            } else {
                redirect("/signin")
            }
            "/registry" -> if (authed) {
                val query = request.query["q"] ?: ""
                Response(200, DashboardPages.registry(data.registry(query), query, theme, pageLayout()))
            } else {
                redirect("/signin")
            }
            "/agents" -> if (authed) {
                Response(200, DashboardPages.agents(data.agents(), theme, pageLayout()))
            } else {
                redirect("/signin")
            }
            "/installations" -> if (authed) {
                Response(
                    200, DashboardPages.installations(data.installations(), theme, pageLayout())
                )
            } else {
                redirect("/signin")
            }
            "/updates" -> if (authed) {
                updatesPage(theme, null)
            } else {
                redirect("/signin")
            }
            "/macros" -> if (authed) {
                Response(200, DashboardPages.macros(data.macros(), theme, pageLayout()))
            } else {
                redirect("/signin")
            }
            "/resources" -> if (authed) {
                Response(200, DashboardPages.resources(data.deviceMetrics(), theme, pageLayout()))
            } else {
                redirect("/signin")
            }
            "/storage" -> if (authed) {
                Response(200, DashboardPages.storage(data.storageRoots(), theme, pageLayout()))
            } else {
                redirect("/signin")
            }
            "/extension" -> if (authed) {
                Response(
                    200,
                    DashboardPages.extension(
                        data.hostStatus(), data.deviceMetrics(),
                        data.deployments(), theme, pageLayout()
                    )
                )
            } else {
                redirect("/signin")
            }
            "/dock" -> if (authed) {
                Response(
                    200,
                    DashboardPages.dock(
                        data.hostStatus(), data.deviceMetrics(),
                        data.deployments(), theme, pageLayout()
                    )
                )
            } else {
                redirect("/signin")
            }
            "/settings" -> if (authed) {
                settingsPage(session!!, theme, null, true)
            } else {
                redirect("/signin")
            }
            else -> when {
                authed && request.path.startsWith("/agents/") -> {
                    val agentId = request.path.removePrefix("/agents/")
                    val detail = if (agentId.isEmpty()) null
                        else data.agentDetail(agentId)
                    if (detail != null) {
                        Response(200, DashboardPages.agentDetail(detail, theme, pageLayout()))
                    } else {
                        Response(404, DashboardPages.notFound(theme, authed = true, layout = pageLayout()))
                    }
                }
                authed && request.path.startsWith("/storage/") -> {
                    val key = request.path.removePrefix("/storage/")
                    val root = data.storageRoots().firstOrNull { it.key == key }
                    if (root != null) {
                        Response(
                            200,
                            DashboardPages.storageRoot(
                                root, data.storageEntries(key), theme,
                                pageLayout()
                            )
                        )
                    } else {
                        Response(404, DashboardPages.notFound(theme, authed = true, layout = pageLayout()))
                    }
                }
                authed -> Response(404, DashboardPages.notFound(theme, authed = true, layout = pageLayout()))
                else -> redirect("/signin")
            }
        }
    }

    /** The stored layout choice, read per render so a
     * change lands on the next page every browser loads. */
    private fun pageLayout(): String = store.layout()

    /** The Deployments page, with an action outcome on
     * top. The create form is not on it: its header button
     * links to the form's own page. */
    private fun deploymentsPage(
        theme: String, notice: String?, noticeOk: Boolean
    ): Response = Response(
        200,
        DashboardPages.deployments(
            data.deployments(), theme, pageLayout(), notice, noticeOk
        )
    )

    /** The New deployment page: the create form with its
     * template and profile choices, and a failed create's
     * notice on top with the form still shown. */
    private fun newDeploymentPage(
        theme: String, notice: String?, noticeOk: Boolean
    ): Response = Response(
        200,
        DashboardPages.newDeployment(
            data.templates(), data.profileChoices(), theme,
            pageLayout(), notice, noticeOk
        )
    )

    /** The Add ons page from the three reads, with an
     * action outcome on top. */
    private fun addonsPage(
        theme: String, notice: String?, noticeOk: Boolean
    ): Response = Response(
        200,
        DashboardPages.addons(
            data.libraryAddons(), data.addonCandidates(),
            data.libraryRuntimes(), theme, pageLayout(), notice, noticeOk
        )
    )

    /** The Updates page from the stored run and the live
     * running flag. */
    private fun updatesPage(theme: String, notice: String?): Response = Response(
        200,
        DashboardPages.updates(
            data.updateRun(), actions.updateAllRunning(), theme,
            pageLayout(), notice
        )
    )

    /** One database's page: its tables, the selected
     * table's rows when a table is named, and a query
     * outcome when one was just run. A database the scan
     * no longer lists answers the list page instead of a
     * detail for a file that is not there. */
    private fun databaseDetailPage(
        request: Request,
        theme: String,
        queryResult: DatabaseQueryResult?,
        queryText: String
    ): Response {
        val rootKey = request.query["root"] ?: ""
        val path = request.query["path"] ?: ""
        val file = data.databases()
            .firstOrNull { it.rootKey == rootKey && it.path == path }
            ?: return Response(
                200,
                DashboardPages.databases(data.databases(), theme, pageLayout())
            )
        val tables = data.databaseTables(rootKey, path)
        val table = request.query["table"]?.takeIf { it.isNotEmpty() }
        val page = request.query["page"]?.toIntOrNull() ?: 0
        val rows = if (table != null && tables != null && table in tables) {
            data.databaseRows(rootKey, path, table, page)
        } else {
            null
        }
        return Response(
            200,
            DashboardPages.databaseDetail(
                file, tables, if (rows != null) table else null, rows,
                queryResult, queryText, theme, pageLayout()
            )
        )
    }

    /** The Settings page for one live session: its session
     * list marks that session as current. */
    private fun settingsPage(
        session: DashboardSessionRecord,
        theme: String,
        notice: String?,
        noticeOk: Boolean
    ): Response {
        val sessions = store.liveSessions(nowMs()).map {
            SessionView(
                createdAt = it.createdAt,
                expiresAt = it.expiresAt,
                current = it.tokenHash == session.tokenHash
            )
        }
        return Response(
            200,
            DashboardPages.settings(
                theme = theme,
                layout = pageLayout(),
                sessions = sessions,
                notice = notice,
                noticeOk = noticeOk,
                widgets = store.overviewWidgets(),
                appVersion = data.appVersion(),
                specVersion = data.hostStatus().specVersion
            )
        )
    }

    private fun routePost(request: Request, theme: String, source: String): Response {
        if (request.path == "/signin") return signIn(request, theme, source)
        if (request.path == "/signout") {
            request.cookie(COOKIE_NAME)?.let {
                val tokenHash = PasswordChain.hashToken(it)
                // The session's shell dies with the
                // session: sign out is one of its three
                // closing paths.
                try { terminal.closeSession(tokenHash) } catch (e: Exception) { }
                store.removeSession(tokenHash)
            }
            return Response(
                303, "",
                mapOf(
                    "Location" to "/signin",
                    "Set-Cookie" to "$COOKIE_NAME=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict"
                )
            )
        }
        // Every remaining post is an action or a page action
        // and answers only behind a session, exactly like
        // the terminal post always has: signed out, it
        // redirects to sign in and nothing runs.
        val session = currentSession(request)
            ?: return redirect("/signin")
        return when (request.path) {
            "/terminal" -> {
                val command = request.form["command"] ?: ""
                Response(
                    200,
                    DashboardPages.terminal(
                        terminal.runCommand(session.tokenHash, command),
                        theme, pageLayout()
                    )
                )
            }
            "/terminal/connect" -> {
                // Connect is the seam's own view: raising
                // the view is what starts this session's
                // shell when none is live.
                Response(
                    200,
                    DashboardPages.terminal(
                        terminal.view(session.tokenHash), theme, pageLayout()
                    )
                )
            }
            "/terminal/disconnect" -> {
                // Disconnect closes this session's shell
                // through the seam's close path, the same
                // path sign out takes, and answers the page
                // in its disconnected state without raising
                // a new shell to render it.
                try { terminal.closeSession(session.tokenHash) }
                catch (e: Exception) { }
                Response(
                    200,
                    DashboardPages.terminal(
                        TerminalView(
                            transcript = "",
                            running = false,
                            notice = "Disconnected. The shell is closed; " +
                                "connect to open a new one.",
                            failed = false
                        ),
                        theme, pageLayout()
                    )
                )
            }
            "/deployments/action" -> {
                val result = actions.deploymentAction(
                    request.form["id"] ?: "",
                    request.form["action"] ?: ""
                )
                deploymentsPage(theme, result.message, result.ok)
            }
            "/deployments/new" -> {
                val result = actions.createDeployment(
                    NewDeploymentRequest(
                        kind = request.form["kind"] ?: "git",
                        templateId = request.form["template"] ?: "",
                        name = request.form["name"] ?: "",
                        gitUrl = request.form["git"] ?: "",
                        branch = request.form["branch"] ?: "",
                        command = request.form["command"] ?: "",
                        port = request.form["port"]?.toIntOrNull() ?: 0,
                        profileName = request.form["profile"] ?: ""
                    )
                )
                // A landed create answers on the Deployments
                // page with its notice, as it always has; a
                // refused one answers on the form's own page,
                // notice on top and the form still shown.
                if (result.ok) {
                    deploymentsPage(theme, result.message, true)
                } else {
                    newDeploymentPage(theme, result.message, false)
                }
            }
            "/databases/query" -> {
                val rootKey = request.form["root"] ?: ""
                val path = request.form["path"] ?: ""
                val sql = request.form["sql"] ?: ""
                val result = data.databaseQuery(rootKey, path, sql)
                val viewRequest = Request(
                    "GET", "/databases/view", request.headers, emptyMap(),
                    mapOf("root" to rootKey, "path" to path)
                )
                databaseDetailPage(viewRequest, theme, result, sql)
            }
            "/settings/layout" -> {
                val name = request.form["layout"] ?: ""
                if (store.setLayout(name)) {
                    settingsPage(session, theme, "Layout saved.", true)
                } else {
                    settingsPage(session, theme, "Unknown layout.", false)
                }
            }
            "/settings/widgets" -> {
                // A checkbox form sends one widget field per
                // checked box; the multi value parse carries
                // them all, and the store keeps only the
                // known card keys.
                val chosen = request.formValues["widget"] ?: emptyList()
                store.setOverviewWidgets(chosen)
                settingsPage(session, theme, "Overview widgets saved.", true)
            }
            "/addons/install" -> {
                val result = actions.installAddon(
                    request.form["url"] ?: "",
                    request.form["sha256"] ?: ""
                )
                addonsPage(theme, result.message, result.ok)
            }
            "/addons/remove" -> {
                val result = actions.removeAddon(request.form["id"] ?: "")
                addonsPage(theme, result.message, result.ok)
            }
            "/macros/run" -> {
                val run = actions.runMacro(request.form["name"] ?: "")
                Response(200, DashboardPages.macros(data.macros(), theme, pageLayout(), run))
            }
            "/updates/run" -> {
                val started = actions.startUpdateAll()
                updatesPage(
                    theme,
                    if (started) {
                        "Update all started. Its results land here when it finishes."
                    } else {
                        "An update all run is already in progress."
                    }
                )
            }
            "/settings/password" -> {
                val record = store.passwordRecord()
                    ?: return Response(403, DashboardPages.locked(theme, pageLayout()))
                val current = request.form["current"] ?: ""
                val newPassword = request.form["new"] ?: ""
                when {
                    !PasswordChain.verify(current, record) -> settingsPage(
                        session, theme,
                        "The current password does not match.", false
                    )
                    newPassword.isEmpty() -> settingsPage(
                        session, theme, "The new password is empty.", false
                    )
                    else -> {
                        store.setPasswordRecord(PasswordChain.create(newPassword))
                        settingsPage(
                            session, theme,
                            "Password changed. Use the new password next time you sign in.",
                            true
                        )
                    }
                }
            }
            "/settings/signout-others" -> {
                val removed = store.removeOtherSessions(
                    session.tokenHash, nowMs()
                )
                for (hash in removed) {
                    try { terminal.closeSession(hash) } catch (e: Exception) { }
                }
                settingsPage(
                    session, theme,
                    if (removed.isEmpty()) {
                        "No other live sessions to sign out."
                    } else {
                        "Signed out ${removed.size} other session(s)."
                    },
                    true
                )
            }
            else -> Response(404, DashboardPages.notFound(theme, authed = true, layout = pageLayout()))
        }
    }

    private fun signIn(request: Request, theme: String, source: String): Response {
        val now = nowMs()
        val limiter = signInLimiter(source, now)
        if (limiter.cooldownUntil > now) {
            val seconds = (limiter.cooldownUntil - now + 999) / 1000
            return Response(
                429, DashboardPages.tooManyAttempts(theme, seconds, pageLayout()),
                mapOf("Retry-After" to seconds.toString())
            )
        }
        val record = store.passwordRecord()
            ?: return Response(403, DashboardPages.locked(theme, pageLayout()))
        val presented = request.form["password"] ?: ""
        if (!PasswordChain.verify(presented, record)) {
            synchronized(limiter) {
                limiter.failures += 1
                if (limiter.failures >= maxFailures) {
                    limiter.failures = 0
                    limiter.cooldownUntil = now + cooldownMs
                }
            }
            return Response(
                401, DashboardPages.signIn(theme, "That password does not match.", pageLayout())
            )
        }
        synchronized(limiter) {
            limiter.failures = 0
            limiter.cooldownUntil = 0
        }
        val token = PasswordChain.newSessionToken(random)
        store.addSession(
            PasswordChain.hashToken(token), now, now + sessionTtlMs
        )
        return Response(
            303, "",
            mapOf(
                "Location" to "/",
                "Set-Cookie" to "$COOKIE_NAME=$token; Path=/; HttpOnly; SameSite=Strict"
            )
        )
    }

    /** The live session record behind the request's cookie,
     * or null: no cookie, a cookie whose hash is unknown, or
     * a session past its expiry all read the same way. */
    private fun currentSession(request: Request): DashboardSessionRecord? {
        val token = request.cookie(COOKIE_NAME) ?: return null
        if (token.isEmpty()) return null
        return store.findSession(PasswordChain.hashToken(token), nowMs())
    }

    private fun redirect(location: String): Response =
        Response(303, "", mapOf("Location" to location))

    // ---- sign in rate limiting ----

    private class Limiter {
        @Volatile var failures: Int = 0
        @Volatile var cooldownUntil: Long = 0L
    }

    private val limiters = HashMap<String, Limiter>()

    @Synchronized
    private fun signInLimiter(source: String, now: Long): Limiter {
        // Sources that have neither failures nor a live
        // cooldown are dropped, so a long running server does
        // not accumulate one entry per address that ever
        // signed in successfully.
        val it = limiters.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value.failures == 0 && entry.value.cooldownUntil <= now) {
                it.remove()
            }
        }
        return limiters.getOrPut(source) { Limiter() }
    }

    companion object {
        /** The production port lives in AgtConfig (the value
         * this default mirrors is asserted against it by the
         * server test, so the two cannot drift apart). */
        const val DEFAULT_PORT = 18790
        const val COOKIE_NAME = "agt_dash_session"
        const val SESSION_TTL_MS = 12L * 60 * 60 * 1000
        const val MAX_SIGN_IN_FAILURES = 5
        const val SIGN_IN_COOLDOWN_MS = 60_000L
        private const val SOCKET_TIMEOUT_MS = 10_000
        private const val MAX_LINE_BYTES = 8192
        private const val MAX_HEADER_BYTES = 16_384
        private const val MAX_BODY_BYTES = 65_536
        private val KNOWN_PATHS =
            setOf(
                "/", "/deployments", "/deployments/new", "/logs", "/timeline", "/terminal", "/signin",
                "/addons", "/registry", "/agents", "/installations", "/updates",
                "/macros", "/resources", "/storage", "/extension", "/settings",
                "/databases", "/domains"
            )
    }
}
