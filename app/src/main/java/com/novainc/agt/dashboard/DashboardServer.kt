package com.novainc.agt.dashboard

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import com.novainc.agt.core.AcceptGuard
import com.novainc.agt.core.BoundedConnectionPool
import com.novainc.agt.core.ResidualCounters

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
 *    null): the website runs its first run setup. The
 *    home page serves the setup page, where the owner
 *    types the setup code the phone's own Settings
 *    screen shows and chooses the first password; every
 *    other page redirects there. There is no default
 *    password and no open mode. The dashboard_password
 *    job kind still works in this state and stays as
 *    the fallback path: a password set either way ends
 *    the setup state, and setting it wipes the setup
 *    code in the same store write.
 * 2. Password set, no live session: everything except the
 *    sign in page, the sign in post and the theme post
 *    redirects to the sign in page.
 * 3. Live session: the pages render.
 *
 * Sessions: a successful sign in mints a random token
 * (PasswordChain.newSessionToken). Only its SHA-256 hex is
 * stored, with an expiry; the token rides a cookie with
 * HttpOnly, SameSite=Strict and Secure. Secure is honest
 * here: the dashboard's remote path is HTTPS through the
 * tunnel, and localhost is a trustworthy origin for the
 * on phone browser, so the cookie still flows on the
 * loopback address the owner actually uses. Sign out
 * destroys the stored session, so the cookie dies with it.
 *
 * CSRF: a second, independent token is minted with each
 * session. Only its SHA-256 hex is kept, on the session
 * record beside the session token's own hash; the raw
 * token rides its own cookie (same attributes) and every
 * state changing form the pages render carries it as a
 * hidden field. A state changing post whose field is
 * missing, or whose hash does not match the session
 * record's, is refused 403 before any action runs. The
 * token a page embeds is taken from the request's CSRF
 * cookie and only when that cookie's hash matches the
 * session record, so a page never prints a token the
 * server would not accept. Sessions recorded before the
 * CSRF field existed carry no hash and cannot match, so
 * their posts are refused until they sign in again (sign
 * out itself stays open to them, so a stale session can
 * always be closed). The sign in form is pre session and
 * carries no token at all: the dashboard exists for the
 * owner and for Phoenix alike, and the browser road with
 * the saved login must pass every time, so sign in is
 * judged by the password chain and the rate limiter
 * alone. The anonymous double submit proof this form
 * once carried refused real sign ins whenever the proof
 * cookie did not come back exactly as minted (a favicon
 * request overwriting it through the sign in redirect, a
 * browser that drops or partitions the cookie, an Origin
 * of null from a sandboxed frame), while protecting
 * against a login forgery that needs the password anyway
 * on a one password dashboard. It was removed at the
 * owner's direction on 2026 12 10; the session and CSRF
 * protections above stand unchanged.
 *
 * Origin: every post except sign in, in every gate
 * state, is checked before routing. Sign in is exempt
 * for the same reason it carries no proof token: the
 * saved login road must pass from any standards
 * compliant browser, including one whose frame sends an
 * Origin of null, and the password chain plus the rate
 * limiter are its gate. When an Origin header is present its
 * host must equal the request's Host header; when Origin
 * is absent but a Referer is present, the same check
 * applies to the Referer. A mismatch (or a source that
 * does not parse to a host at all) is refused 403. A post
 * carrying neither header has nothing to compare and is
 * allowed through to the other gates.
 *
 * Rate limiting: failed sign ins count per source address
 * in memory. At [maxFailures] consecutive failures the
 * source cools down for [cooldownMs]: during the delay its
 * sign in posts answer 429, even a correct password, so a
 * guessing source cannot ride out the limit by waiting for
 * the counter to be checked less often. A success clears
 * the source's count.
 *
 * First run setup posts share that limiter exactly: the
 * same per source counter, the same cooling answer. A
 * setup post is a credential guess surface of the same
 * kind (the setup code is a secret, typed once), so a
 * wrong code counts exactly like a wrong password, and a
 * cooling source is refused before anything it presents
 * is judged. A successful setup clears the count, mints
 * a session exactly as a successful sign in does, and
 * answers with the same cookies and the redirect to the
 * Overview.
 *
 * The theme post is the one state change allowed without a
 * session: it flips only the theme field of the settings
 * record, and the theme switch sits on every page,
 * including the sign in and setup pages, by the owner's
 * item 16 wording (switchable from every page). It reads
 * and writes nothing else. It carries no CSRF token, by
 * choice: it is pre session by design (it sits on the
 * sign in and setup pages, where no session token can
 * exist), so it is guarded instead by the Origin check
 * above, which every post passes before routing, and by
 * its redirect whitelist, and the only field it can touch
 * is the theme.
 *
 * The PC relay post stands outside the session gate
 * by design: the paired computer polls it over the
 * internet road and holds no dashboard session. Its
 * gate is the sealed pair word inside the body,
 * checked before anything is handed over, and its
 * body is bounded like every other post, at a larger
 * cap because a sealed screen reply rides it.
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
    private val log: (String) -> Unit = {},
    private val vault: com.novainc.agt.vault.VaultStore? = null
) {
    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var pool: BoundedConnectionPool? = null

    private val active: MutableSet<Socket> =
        Collections.synchronizedSet(HashSet())

    val isListening: Boolean
        get() = server?.isClosed == false && acceptThread?.isAlive == true

    /** Supervisor check: a listener whose accept thread
     * died is raised again on the same socket, and a
     * server that is down is started. Called on the sync
     * cadence so a dead accept road is noticed and healed
     * instead of leaving a port that answers nothing. */
    @Synchronized
    fun ensureAccepting(): Boolean {
        val socket = server
        if (socket != null && !socket.isClosed) {
            if (acceptThread?.isAlive == true) return true
            log("dashboard accept thread died; raising it again")
            raiseAcceptThread(socket)
            return acceptThread?.isAlive == true
        }
        return start()
    }

    private fun raiseAcceptThread(socket: ServerSocket) {
        if (pool == null) {
            pool = BoundedConnectionPool("agt-dashboard", 16, 32)
        }
        val thread = Thread({ acceptLoop(socket) }, "agt-dashboard")
        thread.isDaemon = true
        acceptThread = thread
        thread.start()
    }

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
        raiseAcceptThread(socket)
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
        pool?.shutdown()
        pool = null
        if (socket != null) {
            try { socket.close() } catch (ignored: Exception) { }
        }
        val open = synchronized(active) { active.toList() }
        for (s in open) {
            try { s.close() } catch (ignored: Exception) { }
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        var failures = 0
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (e: Exception) {
                if (socket.isClosed) return
                failures++
                // Bounded backoff, never a tight spin
                // against a failing listener.
                AcceptGuard.sleepBackoff(failures)
                continue
            }
            failures = 0
            val accepted = pool?.submit { serve(client) } ?: false
            if (!accepted) {
                // Pool and queue full: a clean refusal
                // now, never unbounded connection threads.
                try { client.close() } catch (ignored: Exception) { }
            }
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
        val formValues: Map<String, List<String>> = emptyMap(),
        val bodyStream: InputStream? = null,
        val bodyLength: Long = 0,
        /** The raw post body text, bounded at read time.
         * The relay door reads JSON from here. Form posts
         * keep reading the parsed form as always. */
        val rawBody: String = ""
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
        val headers: Map<String, String> = emptyMap(),
        /** The body's content type: pages are HTML, the web
         * app's live endpoints answer JSON. */
        val contentType: String = "text/html; charset=utf-8",
        /** Set-Cookie values, each emitted as its own header
         * line: a response can set several cookies at once
         * (sign in sets the session and CSRF cookies and
         * clears the anonymous one), and a header map cannot
         * hold the same header three times. */
        val cookies: List<String> = emptyList(),
        val stream: ((java.io.OutputStream) -> Unit)? = null,
        val streamName: String? = null
    )

    /** Plain answer values for socket free route tests. The
     * dispatch seam below runs the same route chain serve
     * runs, without opening a socket or starting the server. */
    data class DispatchAnswer(
        val status: Int,
        val body: String,
        val headers: Map<String, String>,
        val cookies: List<String>,
        val contentType: String
    )

    internal fun dispatch(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        form: Map<String, String> = emptyMap(),
        query: Map<String, String> = emptyMap(),
        rawBody: String = "",
        source: String = "test"
    ): DispatchAnswer {
        val cleanHeaders = headers.mapKeys { it.key.lowercase() }
        val request = Request(
            method.uppercase(), path, cleanHeaders, form, query,
            rawBody = rawBody
        )
        val routed = try {
            route(request, source)
        } catch (e: Exception) {
            Response(
                500,
                DashboardPages.error(store.theme(), pageLayout())
            )
        }
        val response = fragmentIfAsked(
            request, withSpaceBar(request, routed)
        )
        return DispatchAnswer(
            response.status, response.body, response.headers,
            response.cookies, response.contentType
        )
    }

    private fun serve(client: Socket) {
        active += client
        val counterStarted = System.nanoTime()
        var counterName = "dashboard.unknown"
        var counterBytes = 0L
        try {
            client.soTimeout = SOCKET_TIMEOUT_MS
            val request = readRequest(client.getInputStream()) ?: return
            counterName = "dashboard." + request.method + " " +
                request.path.take(48)
            counterBytes = request.rawBody.length.toLong()
            val routed = try {
                route(request, client.inetAddress?.hostAddress ?: "unknown")
            } catch (e: Exception) {
                log("dashboard request failed: ${e.message}")
                Response(500, DashboardPages.error(store.theme(), pageLayout()))
            }
            val response = fragmentIfAsked(
                request, withSpaceBar(request, routed)
            )
            counterBytes += response.body.length.toLong()
            writeResponse(client, response)
        } catch (e: Exception) {
            // A dead or malformed connection ends quietly:
            // there is nobody left to answer.
        } finally {
            ResidualCounters.record(
                counterName,
                durationMs =
                    (System.nanoTime() - counterStarted) / 1_000_000L,
                bytes = counterBytes
            )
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
        val pathOnly = target.substringBefore('?').ifEmpty { "/" }
        if (method == "PUT" && pathOnly == "/api/storage/upload") {
            val length = headers["content-length"]?.toLongOrNull() ?: -1L
            if (length < 0) return null
            val query = parseForm(target.substringAfter('?', ""))
            return Request(method, pathOnly, headers, form, query, formValues, buffered, length)
        }
        var rawBody = ""
        if (method == "POST") {
            val cap = when {
                pathOnly == "/pc/relay" -> MAX_RELAY_BODY_BYTES
                pathOnly.startsWith("/fleet/") &&
                    pathOnly in FLEET_DOOR_PATHS ->
                    MAX_FLEET_BODY_BYTES
                else -> MAX_BODY_BYTES
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            if (length < 0 || length > cap) return null
            if (length > 0) {
                val body = ByteArray(length)
                var read = 0
                while (read < length) {
                    val n = buffered.read(body, read, length - read)
                    if (n < 0) return null
                    read += n
                }
                rawBody = String(body, Charsets.UTF_8)
                val type = headers["content-type"] ?: ""
                if (type.startsWith("application/x-www-form-urlencoded")) {
                    form = parseForm(rawBody)
                    formValues = parseFormValues(rawBody)
                }
            }
        }
        val path = target.substringBefore('?').ifEmpty { "/" }
        val query = parseForm(target.substringAfter('?', ""))
        return Request(
            method, path, headers, form, query, formValues,
            rawBody = rawBody
        )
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
        if (response.stream != null) {
            val head = StringBuilder()
            head.append("HTTP/1.1 ").append(response.status).append(' ')
                .append(reasonFor(response.status)).append("\r\n")
            head.append("Content-Type: ").append(response.contentType).append("\r\n")
            head.append("Connection: close\r\n")
            head.append("X-Content-Type-Options: nosniff\r\n")
            response.streamName?.let {
                head.append("Content-Disposition: attachment; filename*=UTF-8''")
                    .append(java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20"))
                    .append("\r\n")
            }
            head.append("\r\n")
            val out = client.getOutputStream()
            out.write(head.toString().toByteArray(Charsets.UTF_8))
            response.stream.invoke(out)
            out.flush()
            return
        }
        val body = response.body.toByteArray(Charsets.UTF_8)
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(response.status).append(' ')
            .append(reasonFor(response.status)).append("\r\n")
        head.append("Content-Type: ").append(response.contentType).append("\r\n")
        head.append("Content-Length: ").append(body.size).append("\r\n")
        head.append("Connection: close\r\n")
        head.append("X-Content-Type-Options: nosniff\r\n")
        head.append("X-Frame-Options: DENY\r\n")
        for ((k, v) in response.headers) {
            head.append(k).append(": ").append(v).append("\r\n")
        }
        for (cookie in response.cookies) {
            head.append("Set-Cookie: ").append(cookie).append("\r\n")
        }
        head.append("\r\n")
        val out = client.getOutputStream()
        out.write(head.toString().toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    /** The device selector at the top of the shell: one
     * chip per device space, standing on every signed in
     * page so the owner can step from this phone to a
     * paired computer space from anywhere. The marked
     * chip names the device the current page operates:
     * the picked computer on computer pages, this phone
     * everywhere else. The space page renders its own bar
     * with its picked device marked, so it passes through
     * untouched, as do signed out pages, answers that are
     * not pages, and pages with no main region. The list
     * comes from the last real pair reading the data seam
     * holds, never from a fresh call to a computer made
     * just to draw the bar. */
    private fun withSpaceBar(
        request: Request, response: Response
    ): Response {
        if (response.status != 200) return response
        if (!response.contentType.startsWith("text/html")) return response
        if (response.body.contains("space-bar")) return response
        if (currentSession(request) == null) return response
        val open = response.body.indexOf("<main")
        if (open < 0) return response
        val start = response.body.indexOf('>', open)
        if (start < 0) return response
        val devices = try {
            DashboardDeviceSpace.devices(
                DashboardDeviceSpace.localDevice(
                    null, data.hostStatus().deviceId
                ),
                null, data.spaceDevices()
            )
        } catch (e: Exception) {
            return response
        }
        val selectedId = if (
            request.path.startsWith("/fleet/device/")
        ) {
            val fingerprint = request.path
                .removePrefix("/fleet/device/")
                .substringBefore('/')
            val decoded = try {
                java.net.URLDecoder.decode(fingerprint, "UTF-8")
            } catch (e: Exception) {
                fingerprint
            }
            "fleet:" + decoded
        } else if (request.path.startsWith("/pc")) {
            devices.firstOrNull { it.kind == "computer" && it.working }?.id
                ?: DashboardDeviceSpace.LOCAL_ID
        } else {
            DashboardDeviceSpace.LOCAL_ID
        }
        val bar = DashboardDeviceSpace.selector(devices, selectedId)
        val body = response.body.substring(0, start + 1) + bar +
            response.body.substring(start + 1)
        return Response(
            response.status, body, response.headers,
            response.contentType, response.cookies,
            response.stream, response.streamName
        )
    }

    /** One device space page: this phone, a paired
     * computer, or a further AGT device a reader named.
     * The computer list comes from the real pair reading,
     * the same one the computer pages stand on. An
     * unknown device answers not found rather than a
     * dressed up guess. */
    private fun spacePage(
        deviceId: String, theme: String, csrf: String,
        notice: String? = null, noticeOk: Boolean = true
    ): Response {
        val host = data.hostStatus()
        val metrics = data.deviceMetrics()
        val pc = data.pcPage("home", emptyMap())
        val devices = DashboardDeviceSpace.devices(
            DashboardDeviceSpace.localDevice(metrics.model, host.deviceId),
            pc, data.spaceDevices()
        )
        val device = devices.firstOrNull { it.id == deviceId }
            ?: return Response(
                404,
                DashboardPages.notFound(
                    theme, authed = true, layout = pageLayout(),
                    csrf = csrf
                )
            )
        val facts = when (device.kind) {
            "phone" -> DashboardDeviceSpace.localFacts(host, metrics)
            "computer" -> DashboardDeviceSpace.computerFacts(device, pc)
            else -> DashboardDeviceSpace.deviceFacts(device)
        }
        return Response(
            200,
            DashboardDeviceSpace.page(
                DeviceSpaceView(devices, device.id, facts),
                theme, pageLayout(), csrf = csrf,
                notice = notice, noticeOk = noticeOk
            )
        )
    }

    /** The web app fragment answer (dashboard web app
     * build): when the shell page's script asks for a
     * section as a fragment (the X-Agt-Frag header), a page
     * answer is cut down to its main region, with the page
     * title riding a response header, so the script can
     * swap the section in place without loading the whole
     * page. Anything else (a plain browser request, a JSON
     * answer, a redirect, an error page) passes through
     * untouched, so the no script path stays exactly the
     * page by page dashboard it always was. */
    private fun fragmentIfAsked(request: Request, response: Response): Response {
        if (request.headers["x-agt-frag"] != "1") return response
        if (response.status != 200) return response
        if (!response.contentType.startsWith("text/html")) return response
        val fragment = mainFragment(response.body) ?: return response
        val headers = LinkedHashMap(response.headers)
        pageTitle(response.body)?.let { headers["X-Agt-Title"] = it }
        return Response(
            200, fragment, headers, response.contentType, response.cookies
        )
    }

    /** The inner HTML of a rendered page's main region, or
     * null when the page carries none (the plain layout's
     * main counts too). */
    private fun mainFragment(html: String): String? {
        val open = html.indexOf("<main")
        if (open < 0) return null
        val start = html.indexOf('>', open)
        if (start < 0) return null
        val end = html.lastIndexOf("</main>")
        if (end <= start) return null
        return html.substring(start + 1, end)
    }

    /** A rendered page's title, without the dashboard
     * suffix, for the fragment header. */
    private fun pageTitle(html: String): String? {
        val start = html.indexOf("<title>")
        if (start < 0) return null
        val end = html.indexOf("</title>", start)
        if (end < 0) return null
        return html.substring(start + "<title>".length, end)
            .removeSuffix(" · AGT Dashboard")
            .trim()
            .ifEmpty { null }
    }

    private fun reasonFor(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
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
        val machineDoor = request.method == "POST" &&
            (request.path == "/pc/relay" ||
                request.path in FLEET_DOOR_PATHS)
        val theme = if (machineDoor) "" else store.theme()
        // Origin validation stands in front of every post,
        // in every gate state, before any routing: a post
        // whose Origin (or, failing that, Referer) names a
        // different host than the request's own Host header
        // is not this dashboard's browser talking, whatever
        // it asks for.
        if ((request.method == "POST" || request.method == "PUT") &&
            request.path != "/signin" && request.path != "/pc/relay" &&
            request.path !in FLEET_DOOR_PATHS &&
            !originAllowed(request)
        ) {
            return Response(403, DashboardPages.forbidden(theme, pageLayout()))
        }
        // The site icon: the AGT layers mark, answered
        // directly in every gate state, so a browser asking
        // for it is never redirected through the sign in
        // page and the tab carries the mark before sign in.
        if (request.method == "GET" &&
            (request.path == "/favicon.ico" ||
                request.path == "/favicon.svg")
        ) {
            return Response(
                200, DashboardPages.FAVICON_SVG,
                contentType = "image/svg+xml; charset=utf-8"
            )
        }
        // The theme switch sits on every page, so its post is
        // answered in every gate state (see the class doc).
        // It carries no CSRF token, by the choice stated
        // there: pre session by design, guarded by the Origin
        // check above plus its redirect whitelist, and it
        // touches only the theme field.
        if (request.method == "POST" && request.path == "/theme") {
            request.form["theme"]?.let { store.setTheme(it) }
            return redirect(request.headers["referer"]?.let { localPath(it) } ?: "/")
        }
        // The paired computer relay: no session, ever.
        // The sealed pair word in the body is the whole
        // gate and the PC service checks it before any
        // job is handed over or any answer is taken.
        if (request.method == "POST" && request.path == "/pc/relay") {
            val result = actions.pcRelay(request.rawBody)
            return json(
                if (result.ok) 200 else 401, result.message
            )
        }
        // The signed fleet doors: no dashboard session, ever.
        // The signed envelope inside the body is the whole
        // gate. Signature, family, trust, replay, expiry and
        // size checks all stand in the fleet service before
        // anything runs or any queue word is handed over.
        if (request.method == "POST" &&
            request.path in FLEET_DOOR_PATHS
        ) {
            val result = actions.fleetDoor(
                request.path, request.rawBody
            )
            return json(
                if (result.ok) 200 else 401, result.message
            )
        }
        val record = store.passwordRecord()
            ?: return routeSetup(request, theme, source)
        return when (request.method) {
            "GET" -> routeGet(request, theme)
            "POST" -> routePost(request, theme, source)
            "PUT" -> routeUpload(request, theme)
            else -> Response(405, DashboardPages.notFound(theme, authed = false, layout = pageLayout()))
        }
    }

    /** The first run state (dashboard setup build): while
     * no password is set, the website is the setup page and
     * nothing else. The home page and the setup address
     * serve it, the setup post runs it, and every other
     * request redirects to the home page, where the setup
     * page lives. The moment a password exists, [route]
     * stops sending requests here and the ordinary gate
     * takes over. */
    private fun routeSetup(
        request: Request, theme: String, source: String
    ): Response {
        return when {
            request.method == "GET" &&
                (request.path == "/" || request.path == "/setup") ->
                Response(
                    200, DashboardPages.setup(theme, null, pageLayout())
                )
            request.method == "POST" && request.path == "/setup" ->
                setup(request, theme, source)
            else -> redirect("/")
        }
    }

    /** One setup post. The validation order is the brief's:
     * the cooling gate first (a cooling source is refused
     * before anything it presents is judged, with the same
     * 429 answer sign in gives), then the state recheck (a
     * password set since the page was served, by the job
     * plane or a racing setup, ends setup and the answer
     * is the sign in page), then the setup code (constant
     * time against the code the store holds; the typed
     * code is uppercased first, because the code is shown
     * in capitals and a phone keyboard's case is not part
     * of the secret), then the password pair: the two
     * fields equal, and the password not blank, which is
     * the one minimum the dashboard_password job enforces
     * and the rule this path reuses exactly. Every refusal
     * past the state recheck counts against the source's
     * limiter, the same counter sign in uses, and a success
     * clears it.
     *
     * On success the password runs through the chain
     * exactly as the job path runs it (DashboardStore
     * .setPassword is the job's own entry point), which
     * wipes the setup code in the same write, and the
     * answer is a session and the redirect to the
     * Overview, the sign in success shape byte for byte. */
    private fun setup(
        request: Request, theme: String, source: String
    ): Response {
        val now = nowMs()
        val limiter = signInLimiter(source, now)
        if (limiter.cooldownUntil > now) {
            val seconds = (limiter.cooldownUntil - now + 999) / 1000
            return Response(
                429,
                DashboardPages.tooManyAttempts(theme, seconds, pageLayout()),
                mapOf("Retry-After" to seconds.toString())
            )
        }
        if (store.passwordRecord() != null) {
            return redirect("/signin")
        }
        val presented = (request.form["code"] ?: "").trim().uppercase()
        val held = store.storedSetupCode()
        if (held == null || presented.isEmpty() ||
            !tokensEqual(presented, held)
        ) {
            countSetupFailure(limiter, now)
            return Response(
                401,
                DashboardPages.setup(
                    theme, "That setup code does not match.",
                    pageLayout()
                )
            )
        }
        val password = request.form["password"] ?: ""
        val confirm = request.form["confirm"] ?: ""
        if (password != confirm) {
            countSetupFailure(limiter, now)
            return Response(
                400,
                DashboardPages.setup(
                    theme, "The two passwords do not match.",
                    pageLayout()
                )
            )
        }
        if (password.isBlank()) {
            countSetupFailure(limiter, now)
            return Response(
                400,
                DashboardPages.setup(
                    theme,
                    "The password is empty. Choose a password.",
                    pageLayout()
                )
            )
        }
        synchronized(limiter) {
            limiter.failures = 0
            limiter.cooldownUntil = 0
        }
        store.setPassword(password)
        val token = PasswordChain.newSessionToken(random)
        val csrfToken = PasswordChain.newSessionToken(random)
        store.addSession(
            PasswordChain.hashToken(token), now, now + sessionTtlMs,
            PasswordChain.hashToken(csrfToken)
        )
        return Response(
            303, "",
            mapOf("Location" to "/"),
            cookies = listOf(
                cookieHeader(COOKIE_NAME, token),
                cookieHeader(CSRF_COOKIE_NAME, csrfToken),
                clearCookieHeader(ANON_COOKIE_NAME)
            )
        )
    }

    /** One refused setup post, counted exactly the way a
     * failed sign in is counted in [signIn]: at
     * [maxFailures] the counter resets and the source
     * cools down for [cooldownMs]. */
    private fun countSetupFailure(limiter: Limiter, now: Long) {
        synchronized(limiter) {
            limiter.failures += 1
            if (limiter.failures >= maxFailures) {
                limiter.failures = 0
                limiter.cooldownUntil = now + cooldownMs
            }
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
        return candidate.takeIf {
            it in KNOWN_PATHS || it == "/fleet" ||
                it.startsWith("/fleet/device/")
        }
    }

    /** One JSON answer for the web app's live endpoints. */
    private fun json(status: Int, body: String): Response =
        Response(status, body, contentType = "application/json; charset=utf-8")

    /** The terminal long poll (dashboard web app build):
     * the console page asks for the transcript past the
     * offset it already holds, and the server holds the
     * answer open until output lands or the wait runs out,
     * so the console streams without the page hammering the
     * phone. The wait is capped well under the socket
     * timeout, and a resync answer returns at once, since
     * waiting cannot repair an offset. */
    private fun terminalPoll(
        request: Request, session: DashboardSessionRecord
    ): Response {
        val since = request.query["since"]?.toIntOrNull() ?: 0
        val waitMs = (request.query["wait"]?.toLongOrNull() ?: 0L)
            .coerceIn(0L, MAX_POLL_WAIT_MS)
        // Proper wait on the transcript change signal
        // inside the terminal seam. No timer checks here.
        val chunk = terminal.awaitTranscript(session.tokenHash, since, waitMs)
        return json(200, DashboardJson.terminalChunk(chunk))
    }

    private fun routeGet(request: Request, theme: String): Response {
        val session = currentSession(request)
        val authed = session != null
        // The live endpoints ride the same session gate as
        // the pages: signed out, they answer a JSON refusal
        // and no reading leaves the phone.
        if (request.path == "/api/overview") {
            if (session == null) {
                return json(401, "{\"error\":\"signed out\"}")
            }
            return json(
                200,
                DashboardJson.overview(
                    data.hostStatus(), data.deviceMetrics(), data.connections()
                )
            )
        }
        if (request.path == "/api/terminal/poll") {
            if (session == null) {
                return json(401, "{\"error\":\"signed out\"}")
            }
            return terminalPoll(request, session)
        }
        if (request.path == "/api/devices") {
            if (session == null) return json(401, "{\"error\":\"signed out\"}")
            val sig = data.deviceSignature().replace("\\", "").replace("\"", "")
            return json(200, "{\"signature\":\"" + sig + "\"}")
        }
        if (request.path == "/api/storage/download") {
            if (session == null) return redirect("/signin")
            val volume = request.query["volume"] ?: ""
            val path = request.query["path"] ?: ""
            val zip = request.query["zip"] == "1"
            val ready = actions.deviceDownloadReady(volume, path, zip)
            if (!ready.ok) {
                return Response(
                    404, ready.message,
                    contentType = "text/plain; charset=utf-8"
                )
            }
            val name = path.substringAfterLast('/').ifEmpty { "download" } +
                if (zip) ".zip" else ""
            return Response(
                200, "", contentType = "application/octet-stream",
                stream = { out -> actions.deviceDownload(volume, path, zip, out) },
                streamName = name
            )
        }
        // The token the pages embed in their forms: the
        // request's CSRF cookie value, and only when its hash
        // matches the session record (see csrfTokenFor).
        val csrf = if (session != null) csrfTokenFor(request, session) else ""
        return when (request.path) {
            "/signin" -> if (authed) {
                redirect("/")
            } else {
                // The sign in page mints nothing and sets no
                // cookie: the form posts the password alone
                // and the password chain judges it, so the
                // saved login road passes from the owner's
                // phone browser and the Phoenix browser alike.
                Response(
                    200,
                    DashboardPages.signIn(theme, null, pageLayout())
                )
            }
            "/" -> if (authed) {
                Response(
                    200,
                    DashboardPages.home(
                        data.hostStatus(), data.deviceMetrics(), theme,
                        pageLayout(),
                        widgets = store.overviewWidgets()?.toSet(),
                        connections = data.connections(),
                        csrf = csrf,
                        watchdog = data.watchdog()
                    )
                )
            } else {
                redirect("/signin")
            }
            "/deployments" -> if (authed) {
                deploymentsPage(theme, null, true, csrf)
            } else {
                redirect("/signin")
            }
            "/deployments/new" -> if (authed) {
                newDeploymentPage(theme, null, true, csrf)
            } else {
                redirect("/signin")
            }
            "/logs" -> if (authed) {
                Response(
                    200,
                    DashboardPages.logs(
                        data.deploymentLogs(), data.actionLog(), theme,
                        pageLayout(), csrf = csrf
                    )
                )
            } else {
                redirect("/signin")
            }
            "/timeline" -> if (authed) {
                Response(
                    200,
                    DashboardPages.timeline(
                        data.timeline(), theme, pageLayout(), csrf = csrf
                    )
                )
            } else {
                redirect("/signin")
            }
            "/terminal" -> if (session != null) {
                val view = terminal.view(session.tokenHash)
                val offset = terminal.transcriptSince(session.tokenHash, 0).nextOffset
                Response(
                    200,
                    DashboardPages.terminalLive(
                        view, theme, pageLayout(), csrf = csrf, offset = offset
                    )
                )
            } else {
                redirect("/signin")
            }
            "/databases" -> if (authed) {
                Response(
                    200,
                    DashboardPages.databases(
                        data.databases(), theme, pageLayout(), csrf = csrf
                    )
                )
            } else {
                redirect("/signin")
            }
            "/databases/view" -> if (authed) {
                databaseDetailPage(request, theme, null, "", csrf)
            } else {
                redirect("/signin")
            }
            "/domains" -> if (authed) {
                Response(
                    200,
                    DashboardPages.domains(
                        data.domains(), theme, pageLayout(), csrf = csrf
                    )
                )
            } else {
                redirect("/signin")
            }
            "/vault" -> if (authed) { Response(200, DashboardPages.vault(theme, pageLayout(), csrf = csrf, entries = vault?.let { v -> listOf("phoenix","little_phoenix","archer").flatMap { a -> v.names(a).map { n -> a to n } } } ?: emptyList())) } else { redirect("/signin") }
            "/addons" -> if (authed) {
                addonsPage(theme, null, true, csrf)
            } else {
                redirect("/signin")
            }
            "/registry" -> if (authed) {
                val query = request.query["q"] ?: ""
                Response(
                    200,
                    DashboardPages.registry(
                        data.registry(query), query, theme, pageLayout(),
                        csrf = csrf
                    )
                )
            } else {
                redirect("/signin")
            }
            "/agents" -> if (authed) {
                Response(
                    200,
                    DashboardPages.agents(
                        data.agents(), theme, pageLayout(), csrf = csrf
                    )
                )
            } else {
                redirect("/signin")
            }
            "/installations" -> if (authed) {
                Response(
                    200,
                    DashboardPages.installations(
                        data.installations(), theme, pageLayout(), csrf = csrf
                    )
                )
            } else {
                redirect("/signin")
            }
            "/updates" -> if (authed) {
                updatesPage(theme, null, csrf)
            } else {
                redirect("/signin")
            }
            "/macros" -> if (authed) {
                Response(
                    200,
                    DashboardPages.macros(
                        data.macros(), theme, pageLayout(), csrf = csrf
                    )
                )
            } else {
                redirect("/signin")
            }
            "/resources" -> if (authed) {
                Response(
                    200,
                    DashboardPages.resources(
                        data.deviceMetrics(), theme, pageLayout(), csrf = csrf
                    )
                )
            } else {
                redirect("/signin")
            }
            "/storage" -> if (authed) {
                Response(
                    200,
                    DashboardPages.storage(
                        data.storageRoots(), theme, pageLayout(), csrf = csrf
                    )
                )
            } else {
                redirect("/signin")
            }
            "/extension" -> if (authed) {
                Response(
                    200,
                    DashboardPages.extension(
                        data.hostStatus(), data.deviceMetrics(),
                        data.deployments(), theme, pageLayout(), csrf = csrf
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
                        data.deployments(), theme, pageLayout(), csrf = csrf
                    )
                )
            } else {
                redirect("/signin")
            }
            "/space" -> if (authed) {
                spacePage(
                    request.query["device"]
                        ?: DashboardDeviceSpace.LOCAL_ID,
                    theme, csrf
                )
            } else { redirect("/signin") }
            "/fleet" -> if (authed) {
                Response(
                    200,
                    DashboardFleet.listPage(
                        data.fleetDevices(), data.fleetQueue(),
                        request.query["q"] ?: "",
                        request.query["group"] ?: "all",
                        theme, pageLayout(), csrf,
                        watchdog = data.watchdog()
                    )
                )
            } else { redirect("/signin") }
            "/usb" -> if (authed) {
                Response(200, DashboardDevicePages.usb(
                    data.usbPage(request.query["volume"] ?: "", request.query["path"] ?: ""),
                    theme, pageLayout(), csrf = csrf))
            } else { redirect("/signin") }
            "/sd" -> if (authed) {
                Response(200, DashboardDevicePages.sd(
                    data.sdPage(request.query["volume"] ?: "", request.query["path"] ?: "",
                        request.query["q"] ?: "", request.query["biggest"] == "1"),
                    theme, pageLayout(), csrf = csrf))
            } else { redirect("/signin") }
            "/ram" -> if (authed) {
                Response(200, DashboardDevicePages.ram(
                    data.ramPage(), theme, pageLayout(), csrf = csrf))
            } else { redirect("/signin") }
            "/pc", "/pc/computers", "/pc/power", "/pc/audit",
            "/pc/revoke", "/pc/files", "/pc/terminal", "/pc/programs",
            "/pc/screen", "/pc/usb", "/pc/root", "/pc/approvals",
            "/pc/pairing", "/pc/deployments", "/pc/logs",
            "/pc/resources", "/pc/storage", "/pc/extension",
            "/pc/settings", "/pc/addons", "/pc/domains",
            "/pc/databases" -> if (authed) {
                val section = request.path.removePrefix("/pc/")
                    .ifEmpty { "home" }
                Response(200, DashboardPcPages.page(
                    data.pcPage(section, request.query),
                    theme, pageLayout(), csrf = csrf))
            } else { redirect("/signin") }
            "/settings" -> if (authed) {
                settingsPage(session!!, theme, null, true, csrf)
            } else {
                redirect("/signin")
            }
            else -> when {
                authed && request.path.startsWith("/fleet/device/") -> {
                    val rest = request.path
                        .removePrefix("/fleet/device/")
                    val parts = rest.split('/', limit = 2)
                    val fingerprint = try {
                        java.net.URLDecoder.decode(parts[0], "UTF-8")
                    } catch (e: Exception) {
                        parts[0]
                    }
                    val section = if (parts.size == 2) {
                        parts[1].substringBefore('/')
                            .ifBlank { "overview" }
                    } else {
                        "overview"
                    }
                    val view = if (
                        DashboardFleet.SECTIONS.any {
                            it.first == section
                        }
                    ) {
                        data.fleetSection(
                            fingerprint, section, request.query
                        )
                    } else {
                        null
                    }
                    if (view != null) {
                        Response(
                            200,
                            DashboardFleet.sectionPage(
                                view, theme, pageLayout(), csrf,
                                query = request.query
                            )
                        )
                    } else {
                        Response(
                            404,
                            DashboardPages.notFound(
                                theme, authed = true,
                                layout = pageLayout(), csrf = csrf
                            )
                        )
                    }
                }
                authed && request.path.startsWith("/agents/") -> {
                    val agentId = request.path.removePrefix("/agents/")
                    val detail = if (agentId.isEmpty()) null
                        else data.agentDetail(agentId)
                    if (detail != null) {
                        Response(
                            200,
                            DashboardPages.agentDetail(
                                detail, theme, pageLayout(), csrf = csrf
                            )
                        )
                    } else {
                        Response(
                            404,
                            DashboardPages.notFound(
                                theme, authed = true, layout = pageLayout(),
                                csrf = csrf
                            )
                        )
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
                                pageLayout(), csrf = csrf
                            )
                        )
                    } else {
                        Response(
                            404,
                            DashboardPages.notFound(
                                theme, authed = true, layout = pageLayout(),
                                csrf = csrf
                            )
                        )
                    }
                }
                authed -> Response(
                    404,
                    DashboardPages.notFound(
                        theme, authed = true, layout = pageLayout(), csrf = csrf
                    )
                )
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
        theme: String, notice: String?, noticeOk: Boolean, csrf: String
    ): Response = Response(
        200,
        DashboardPages.deployments(
            data.deployments(), theme, pageLayout(), notice, noticeOk,
            csrf = csrf
        )
    )

    /** The New deployment page: the create form with its
     * template and profile choices, and a failed create's
     * notice on top with the form still shown. */
    private fun newDeploymentPage(
        theme: String, notice: String?, noticeOk: Boolean, csrf: String
    ): Response = Response(
        200,
        DashboardPages.newDeployment(
            data.templates(), data.profileChoices(), theme,
            pageLayout(), notice, noticeOk, csrf = csrf
        )
    )

    /** The Add ons page from the three reads, with an
     * action outcome on top. */
    private fun addonsPage(
        theme: String, notice: String?, noticeOk: Boolean, csrf: String
    ): Response = Response(
        200,
        DashboardPages.addons(
            data.libraryAddons(), data.addonCandidates(),
            data.libraryRuntimes(), theme, pageLayout(), notice, noticeOk,
            csrf = csrf
        )
    )

    /** The Updates page from the stored run and the live
     * running flag. */
    private fun updatesPage(
        theme: String, notice: String?, csrf: String
    ): Response = Response(
        200,
        DashboardPages.updates(
            data.updateRun(), actions.updateAllRunning(), theme,
            pageLayout(), notice, csrf = csrf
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
        queryText: String,
        csrf: String
    ): Response {
        val rootKey = request.query["root"] ?: ""
        val path = request.query["path"] ?: ""
        val file = data.databases()
            .firstOrNull { it.rootKey == rootKey && it.path == path }
            ?: return Response(
                200,
                DashboardPages.databases(
                    data.databases(), theme, pageLayout(), csrf = csrf
                )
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
                queryResult, queryText, theme, pageLayout(), csrf = csrf
            )
        )
    }

    /** The Settings page for one live session: its session
     * list marks that session as current. */
    private fun settingsPage(
        session: DashboardSessionRecord,
        theme: String,
        notice: String?,
        noticeOk: Boolean,
        csrf: String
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
                specVersion = data.hostStatus().specVersion,
                csrf = csrf
            )
        )
    }

    private fun routeUpload(request: Request, theme: String): Response {
        val session = currentSession(request) ?: return json(401, "{\"error\":\"signed out\"}")
        if (!csrfAccepted(request, session)) {
            return Response(403, DashboardPages.forbidden(theme, pageLayout()))
        }
        val input = request.bodyStream ?: return json(400, "{\"error\":\"no body\"}")
        val result = actions.deviceUpload(
            request.query["volume"] ?: "", request.query["dir"] ?: "",
            request.query["name"] ?: "", input, request.bodyLength
        )
        return Response(if (result.ok) 200 else 400, result.message,
            contentType = "text/plain; charset=utf-8")
    }

    private fun routePost(request: Request, theme: String, source: String): Response {
        if (request.path == "/vault") {
            val agent = request.form["agent"] ?: ""
            val name = request.form["name"] ?: ""
            val value = request.form["value"] ?: ""
            val action = request.form["action"] ?: "save"
            if (action == "delete") vault?.delete(agent, name) else vault?.set(agent, name, value)
            return redirect("/vault")
        }
        if (request.path == "/signin") return signIn(request, theme, source)
        if (request.path == "/signout") {
            // Sign out carries the session's CSRF token like
            // every other state changing post, with one
            // exception: a session recorded before CSRF
            // hashes existed has nothing to match against,
            // and it must still be closable, so the check
            // applies only when the live record carries a
            // hash. A request with no live session signs out
            // nothing and answers as it always has.
            val live = currentSession(request)
            if (live != null && live.csrfHash.isNotEmpty() &&
                !csrfAccepted(request, live)
            ) {
                return Response(
                    403, DashboardPages.forbidden(theme, pageLayout())
                )
            }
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
                mapOf("Location" to "/signin"),
                cookies = listOf(
                    clearCookieHeader(COOKIE_NAME),
                    clearCookieHeader(CSRF_COOKIE_NAME),
                    clearCookieHeader(ANON_COOKIE_NAME)
                )
            )
        }
        // Every remaining post is an action or a page action
        // and answers only behind a session, exactly like
        // the terminal post always has: signed out, it
        // redirects to sign in and nothing runs.
        val session = currentSession(request)
            ?: return redirect("/signin")
        // The CSRF gate stands in front of every action: a
        // post whose token field is missing, or whose hash
        // does not match the session record's, is refused
        // here and nothing below this line runs for it.
        if (!csrfAccepted(request, session)) {
            return Response(403, DashboardPages.forbidden(theme, pageLayout()))
        }
        val csrf = csrfTokenFor(request, session)
        if (request.path.startsWith("/fleet/device/") &&
            request.path.endsWith("/action")
        ) {
            val rest = request.path
                .removePrefix("/fleet/device/")
                .removeSuffix("/action")
            val parts = rest.split('/', limit = 2)
            val fingerprint = try {
                java.net.URLDecoder.decode(parts[0], "UTF-8")
            } catch (e: Exception) {
                parts[0]
            }
            val section = if (parts.size == 2) {
                parts[1].ifBlank { "overview" }
            } else {
                "overview"
            }
            val result = actions.fleetAction(
                fingerprint,
                request.form["op"] ?: "",
                request.form
            )
            val view = data.fleetSection(
                fingerprint, section, emptyMap()
            ) ?: return Response(
                404,
                DashboardPages.notFound(
                    theme, authed = true, layout = pageLayout(),
                    csrf = csrf
                )
            )
            return Response(
                200,
                DashboardFleet.sectionPage(
                    view, theme, pageLayout(), csrf,
                    notice = result.message,
                    noticeOk = result.ok
                )
            )
        }
        return when (request.path) {
            "/api/terminal/input" -> {
                val view = terminal.sendInput(
                    session.tokenHash, request.form["keys"] ?: ""
                )
                json(
                    200,
                    DashboardJson.terminalState(
                        view,
                        terminal.transcriptSince(session.tokenHash, 0).nextOffset
                    )
                )
            }
            "/api/terminal/resize" -> {
                val rows = request.form["rows"]?.toIntOrNull() ?: 40
                val cols = request.form["cols"]?.toIntOrNull() ?: 120
                val view = terminal.resize(session.tokenHash, rows, cols)
                json(
                    200,
                    DashboardJson.terminalState(
                        view,
                        terminal.transcriptSince(session.tokenHash, 0).nextOffset
                    )
                )
            }
            "/api/terminal/connect" -> {
                val view = terminal.view(session.tokenHash)
                json(
                    200,
                    DashboardJson.terminalState(
                        view,
                        terminal.transcriptSince(session.tokenHash, 0).nextOffset
                    )
                )
            }
            "/api/terminal/disconnect" -> {
                try { terminal.closeSession(session.tokenHash) }
                catch (e: Exception) { }
                json(
                    200,
                    DashboardJson.terminalState(
                        TerminalView(
                            transcript = "",
                            running = false,
                            notice = "Disconnected. The shell is closed; " +
                                "connect to open a new one.",
                            failed = false
                        ),
                        0
                    )
                )
            }
            "/terminal" -> {
                val command = request.form["command"] ?: ""
                Response(
                    200,
                    DashboardPages.terminal(
                        terminal.runCommand(session.tokenHash, command),
                        theme, pageLayout(), csrf = csrf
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
                        terminal.view(session.tokenHash), theme,
                        pageLayout(), csrf = csrf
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
                        theme, pageLayout(), csrf = csrf
                    )
                )
            }
            "/devices/action" -> {
                val result = actions.deviceAction(
                    request.form["op"] ?: "", request.form)
                val back = request.headers["referer"]?.let { localPath(it) } ?: "/usb"
                val viewTheme = theme
                when (back) {
                    "/sd" -> Response(200, DashboardDevicePages.sd(
                        data.sdPage(request.form["volume"] ?: "", "", "", false),
                        viewTheme, pageLayout(), csrf = csrf,
                        notice = result.message, noticeOk = result.ok))
                    "/ram" -> Response(200, DashboardDevicePages.ram(
                        data.ramPage(), viewTheme, pageLayout(), csrf = csrf,
                        notice = result.message, noticeOk = result.ok))
                    else -> Response(200, DashboardDevicePages.usb(
                        data.usbPage(request.form["volume"] ?: "", ""),
                        viewTheme, pageLayout(), csrf = csrf,
                        notice = result.message, noticeOk = result.ok))
                }
            }
            "/pc/action" -> {
                val result = actions.pcAction(
                    request.form["op"] ?: "", request.form)
                val section = request.form["section"]
                    ?.takeIf {
                        it in setOf(
                            "home", "computers", "power", "audit",
                            "revoke", "files", "terminal", "programs",
                            "screen", "usb", "root", "approvals",
                            "pairing", "space", "deployments",
                            "logs", "resources", "storage",
                            "extension", "settings", "addons",
                            "domains", "databases"
                        )
                    } ?: "home"
                if (section == "space") {
                    val picked = request.form["computer"] ?: ""
                    return spacePage(
                        DashboardDeviceSpace.computerId(picked),
                        theme, csrf,
                        notice = result.message, noticeOk = result.ok
                    )
                }
                val query = mutableMapOf<String, String>()
                request.form["folder"]?.takeIf { it.isNotEmpty() }
                    ?.let { query["path"] = it }
                request.form["computer"]?.takeIf { it.isNotEmpty() }
                    ?.let { query["computer"] = it }
                for (key in listOf("target", "q", "table")) {
                    request.form[key]?.takeIf { it.isNotEmpty() }
                        ?.let { query[key] = it }
                }
                Response(200, DashboardPcPages.page(
                    data.pcPage(section, query),
                    theme, pageLayout(), csrf = csrf,
                    notice = result.message, noticeOk = result.ok))
            }
            "/deployments/action" -> {
                val result = actions.deploymentAction(
                    request.form["id"] ?: "",
                    request.form["action"] ?: ""
                )
                deploymentsPage(theme, result.message, result.ok, csrf)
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
                    deploymentsPage(theme, result.message, true, csrf)
                } else {
                    newDeploymentPage(theme, result.message, false, csrf)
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
                databaseDetailPage(viewRequest, theme, result, sql, csrf)
            }
            "/settings/layout" -> {
                val name = request.form["layout"] ?: ""
                if (store.setLayout(name)) {
                    settingsPage(session, theme, "Layout saved.", true, csrf)
                } else {
                    settingsPage(session, theme, "Unknown layout.", false, csrf)
                }
            }
            "/settings/widgets" -> {
                // A checkbox form sends one widget field per
                // checked box; the multi value parse carries
                // them all, and the store keeps only the
                // known card keys.
                val chosen = request.formValues["widget"] ?: emptyList()
                store.setOverviewWidgets(chosen)
                settingsPage(session, theme, "Overview widgets saved.", true, csrf)
            }
            "/addons/install" -> {
                val result = actions.installAddon(
                    request.form["url"] ?: "",
                    request.form["sha256"] ?: ""
                )
                addonsPage(theme, result.message, result.ok, csrf)
            }
            "/addons/remove" -> {
                val result = actions.removeAddon(request.form["id"] ?: "")
                addonsPage(theme, result.message, result.ok, csrf)
            }
            "/macros/run" -> {
                val run = actions.runMacro(request.form["name"] ?: "")
                Response(
                    200,
                    DashboardPages.macros(
                        data.macros(), theme, pageLayout(), run, csrf = csrf
                    )
                )
            }
            "/updates/run" -> {
                val started = actions.startUpdateAll()
                updatesPage(
                    theme,
                    if (started) {
                        "Update all started. Its results land here when it finishes."
                    } else {
                        "An update all run is already in progress."
                    },
                    csrf
                )
            }
            "/settings/password" -> {
                val record = store.passwordRecord()
                    ?: return redirect("/")
                val current = request.form["current"] ?: ""
                val newPassword = request.form["new"] ?: ""
                when {
                    !PasswordChain.verify(current, record) -> settingsPage(
                        session, theme,
                        "The current password does not match.", false, csrf
                    )
                    newPassword.isEmpty() -> settingsPage(
                        session, theme, "The new password is empty.", false,
                        csrf
                    )
                    else -> {
                        store.setPasswordRecord(PasswordChain.create(newPassword))
                        settingsPage(
                            session, theme,
                            "Password changed. Use the new password next time you sign in.",
                            true, csrf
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
                    true, csrf
                )
            }
            else -> Response(
                404,
                DashboardPages.notFound(
                    theme, authed = true, layout = pageLayout(), csrf = csrf
                )
            )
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
        // The gate in route has already answered the no
        // password state, so a record is present here; the
        // elvis is the fail closed answer if one ever is
        // not, and it sends the browser to the setup page.
        val record = store.passwordRecord()
            ?: return redirect("/")
        // No proof token stands in front of the password:
        // the password chain and the rate limiter are the
        // whole gate, by the owner's direction, so the
        // saved login passes from any browser that can post
        // the form, cookie or no cookie.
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
                401,
                DashboardPages.signIn(
                    theme, "That password does not match.", pageLayout()
                )
            )
        }
        synchronized(limiter) {
            limiter.failures = 0
            limiter.cooldownUntil = 0
        }
        val token = PasswordChain.newSessionToken(random)
        val csrfToken = PasswordChain.newSessionToken(random)
        store.addSession(
            PasswordChain.hashToken(token), now, now + sessionTtlMs,
            PasswordChain.hashToken(csrfToken)
        )
        return Response(
            303, "",
            mapOf("Location" to "/"),
            cookies = listOf(
                cookieHeader(COOKIE_NAME, token),
                cookieHeader(CSRF_COOKIE_NAME, csrfToken),
                clearCookieHeader(ANON_COOKIE_NAME)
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

    // ---- CSRF and Origin ----

    /** One cookie's Set-Cookie value, with the attributes
     * every dashboard cookie carries: HttpOnly (no script
     * reads it), SameSite=Strict (no cross site request
     * carries it) and Secure (the remote path is HTTPS
     * through the tunnel, and localhost is a trustworthy
     * origin for the on phone browser, so the loopback flow
     * is not starved by it). */
    private fun cookieHeader(name: String, value: String): String =
        "$name=$value; Path=/; HttpOnly; SameSite=Strict; Secure"

    /** The clearing form of [cookieHeader]: same attributes,
     * empty value, already expired. */
    private fun clearCookieHeader(name: String): String =
        "$name=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict; Secure"

    /** A constant time string comparison for token material,
     * so a refusal leaks nothing about how close a guess
     * was. */
    private fun tokensEqual(a: String, b: String): Boolean =
        MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8)
        )

    /** The CSRF token the pages may embed for [session]: the
     * request's CSRF cookie value, returned only when its
     * hash matches the hash the session record keeps. Any
     * other case (no cookie, an empty cookie, a record with
     * no hash, a hash that does not match) yields the empty
     * token, which renders no form field, so the post that
     * follows is refused rather than waved through. */
    private fun csrfTokenFor(
        request: Request, session: DashboardSessionRecord
    ): String {
        if (session.csrfHash.isEmpty()) return ""
        val presented = request.cookie(CSRF_COOKIE_NAME) ?: return ""
        if (presented.isEmpty()) return ""
        return if (tokensEqual(PasswordChain.hashToken(presented), session.csrfHash)) {
            presented
        } else {
            ""
        }
    }

    /** Whether a state changing post may run for [session]:
     * its csrf form field hashes to the hash the session
     * record keeps. A record with no hash (a session from
     * before the field existed) accepts nothing. */
    private fun csrfAccepted(
        request: Request, session: DashboardSessionRecord
    ): Boolean {
        if (session.csrfHash.isEmpty()) return false
        val presented = request.form[CSRF_FIELD] ?: request.headers["x-agt-csrf"] ?: return false
        if (presented.isEmpty()) return false
        return tokensEqual(PasswordChain.hashToken(presented), session.csrfHash)
    }

    /** Whether a post's origin proof matches its Host: the
     * Origin header when one is present, else the Referer
     * when one is present, else nothing to compare (a post
     * from a client that sends neither, which the remaining
     * gates still judge). A source that does not parse to a
     * host never matches. */
    private fun originAllowed(request: Request): Boolean {
        val host = request.headers["host"] ?: return true
        val source = request.headers["origin"]
            ?: request.headers["referer"]
            ?: return true
        val sourceHost = hostOf(source) ?: return false
        return sourceHost.equals(host, ignoreCase = true)
    }

    /** The host (with port, when the URL carries one) of an
     * absolute URL, or null when it does not parse as one. */
    private fun hostOf(url: String): String? {
        val afterScheme = url.substringAfter("://", "")
        if (afterScheme.isEmpty()) return null
        val host = afterScheme.substringBefore('/')
            .substringBefore('?').substringBefore('#')
        return host.ifEmpty { null }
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
        /** The cookie carrying the session's CSRF token (the
         * raw token; only its hash is stored, on the session
         * record). */
        const val CSRF_COOKIE_NAME = "agt_dash_csrf"
        /** The cookie that once carried the anonymous
         * double submit token for the sign in form. Sign in
         * no longer mints or checks it; the name stays so a
         * successful sign in and a sign out still clear any
         * stale copy an older build left in a browser. */
        const val ANON_COOKIE_NAME = "agt_dash_anon"
        /** The form field every state changing form carries
         * its token in, the sign in form included. */
        const val CSRF_FIELD = "csrf"
        const val SESSION_TTL_MS = 12L * 60 * 60 * 1000
        /** The life a minted sign in proof once carried.
         * No proof is minted any more; the value stays for
         * the store records older builds wrote. */
        const val ANON_PROOF_TTL_MS = 60L * 60 * 1000
        /** The terminal long poll's longest hold, kept well
         * under the socket timeout so the answer always
         * lands before the connection is cut. */
        const val MAX_POLL_WAIT_MS = 5_000L
        private const val POLL_STEP_MS = 150L
        const val MAX_SIGN_IN_FAILURES = 5
        const val SIGN_IN_COOLDOWN_MS = 60_000L
        private const val SOCKET_TIMEOUT_MS = 10_000
        private const val MAX_LINE_BYTES = 8192
        private const val MAX_HEADER_BYTES = 16_384
        private const val MAX_BODY_BYTES = 65_536
        private const val MAX_RELAY_BODY_BYTES = 16 * 1024 * 1024
        private const val MAX_FLEET_BODY_BYTES = 1024 * 1024
        private val FLEET_DOOR_PATHS = setOf(
            "/fleet/hello", "/fleet/request",
            "/fleet/poll", "/fleet/result",
            "/fleet/activate", "/fleet/renew",
            "/fleet/approve", "/fleet/pending",
            "/fleet/revoke"
        )
        private val KNOWN_PATHS =
            setOf(
                "/", "/setup", "/deployments", "/deployments/new", "/logs", "/timeline", "/terminal", "/signin",
                "/addons", "/vault", "/registry", "/agents", "/installations", "/updates",
                "/macros", "/resources", "/storage", "/extension", "/settings",
                "/databases", "/domains", "/usb", "/sd", "/ram", "/dock",
                "/space", "/fleet",
                "/pc", "/pc/computers", "/pc/power", "/pc/audit",
                "/pc/revoke", "/pc/files", "/pc/terminal", "/pc/programs",
                "/pc/screen", "/pc/usb", "/pc/root", "/pc/approvals",
                "/pc/pairing", "/pc/deployments", "/pc/logs",
                "/pc/resources", "/pc/storage", "/pc/extension",
                "/pc/settings", "/pc/addons", "/pc/domains",
                "/pc/databases"
            )
    }
}
