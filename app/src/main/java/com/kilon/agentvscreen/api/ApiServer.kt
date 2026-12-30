package com.kilon.agentvscreen.api

import com.kilon.agentvscreen.core.LitAdvice

import android.content.Context
import com.kilon.agentvscreen.cmd.ExportBridge
import com.kilon.agentvscreen.cmd.NodeContent
import com.kilon.agentvscreen.core.BackgroundOperation as BridgeOp
import com.kilon.agentvscreen.core.DisplayCallMetrics
import com.kilon.agentvscreen.core.DisplayCallStats
import com.kilon.agentvscreen.BuildConfig
import com.kilon.agentvscreen.cmd.NativeOffloadRequest
import com.kilon.agentvscreen.cmd.NativeOffloadResult
import com.kilon.agentvscreen.cmd.ShotStore
import com.kilon.agentvscreen.cmd.VScreenOffloadHandler
import com.kilon.agentvscreen.host.AppLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * The one door every agent comes through: a tiny HTTP server on 127.0.0.1 (never on the network).
 *
 *   GET  /v1/ping            no token  — is it running, which version
 *   GET  /v1/help            no token  — the full command reference (same text as `vscreen help all`)
 *   GET  /cli                no token  — the `vscreen` shell client (curl based)
 *   POST /v1/run             token     — run one command: JSON {"args":[…]} or {"cmd":"act \"…\""} or form a=…&a=…
 *   GET  /v1/shot/<name>     token     — a picture a command referenced
 *   GET  /v1/events          token     — events posted by keeps (?session=&wait=30s)
 *   POST /mcp                token     — Model Context Protocol (streamable HTTP, JSON responses)
 *
 * Token: `Authorization: Bearer <t>`, `X-VScreen-Token: <t>` or `?token=<t>`. Session (who owns the screen):
 * `X-VScreen-Session`, `session=` or the JSON field, default "default". Requests that carry a browser Origin or a
 * Host other than localhost are refused, so a web page cannot drive the phone.
 */
class ApiServer(private val ctx: Context) {
    fun ctxFiles(): Context = ctx
    private val TAG = "ApiServer"
    private val handler = VScreenOffloadHandler(ctx)
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "vscreen-http").apply { isDaemon = true } }
    @Volatile private var server: ServerSocket? = null
    @Volatile var lastError: String? = null; private set
    @Volatile var requests = 0L; private set
    @Volatile var lastClient: String? = null; private set
    @Volatile var lastCaller: String? = null; private set

    val running: Boolean get() = server?.isClosed == false

    /** 1.2: the extra socket on this phone's Tailscale address (null: off, or no tailnet address now). */
    @Volatile private var tailServer: ServerSocket? = null
    @Volatile var tailAddress: String? = null; private set
    @Volatile private var tailWatch: Thread? = null

    /** Called when [lastError] / listening changes (the notification shows it). */
    @Volatile var onChange: (() -> Unit)? = null
    @Volatile private var retry: Thread? = null
    @Volatile var bindFailures = 0; private set

    private val listenerGeneration = ListenerGeneration()

    @Synchronized fun start(port: Int) {
        PortSettingsPolicy.requireValid(port)
        stop()
        val generation = listenerGeneration.current()
        if (ApiConfig.tailnet) startTailnet(port, generation)
        if (!bindLocal(port, generation)) retryBind(port, generation)
    }

    /**
     * Bind 127.0.0.1:[port]. SO_REUSEADDR must be set BEFORE bind (setting it on a bound socket does nothing), so a
     * restart never trips over connections of the previous run still in TIME_WAIT.
     */
    @Synchronized private fun bindLocal(port: Int, generation: Long, owner: String? = null): Boolean {
        if (!listenerGeneration.isCurrent(generation) || Thread.currentThread().isInterrupted) return true
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 50)
        } catch (e: Exception) {
            runCatching { ss.close() }
            bindFailures++
            lastError = "端口 $port 被占用：${owner ?: "正在查是谁占着"}，正在自动重试（第 $bindFailures 次）"
            AppLogger.warning(TAG, "bind $port: ${e.message} — ${owner ?: "?"}")
            onChange?.invoke()
            return false
        }
        server = ss; lastError = null
        if (bindFailures > 0) AppLogger.info(TAG, "port $port free again after $bindFailures failed tries")
        bindFailures = 0
        Thread({ acceptLoop(ss) }, "vscreen-http-accept").apply { isDaemon = true }.start()
        AppLogger.info(TAG, "listening on 127.0.0.1:$port")
        onChange?.invoke()
        return true
    }

    /**
     * Retry the chosen port (1 s, 2 s, 4 s … 15 s) without assuming the owner is a dying process.
     * Coexisting apps may keep it forever; the native port editor is always available.
     * A listener generation prevents a delayed old retry from binding after a port change.
     */
    private fun retryBind(port: Int, generation: Long) {
        retry = Thread({
            var wait = 1_000L
            while (!Thread.currentThread().isInterrupted && listenerGeneration.isCurrent(generation) && server == null) {
                val who = portOwner(port)
                if (!listenerGeneration.isCurrent(generation) || Thread.currentThread().isInterrupted) break
                try { Thread.sleep(wait) } catch (_: InterruptedException) { break }
                if (bindLocal(port, generation, who)) break
                wait = (wait * 2).coerceAtMost(15_000L)
            }
        }, "vscreen-http-rebind").apply { isDaemon = true }.also { it.start() }
    }

    /** Who holds 127.0.0.1:[port] — asked over the port itself (not on the main thread). */
    private fun portOwner(port: Int): String = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 800)
            s.soTimeout = 1_500
            s.getOutputStream().write("GET /v1/ping HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
            val buf = ByteArray(4096); var n = 0
            val inp = s.getInputStream()
            while (n < buf.size) { val k = inp.read(buf, n, buf.size - n); if (k <= 0) break; n += k }
            val txt = String(buf, 0, n, Charsets.UTF_8)
            if ("agent-vscreen" in txt) {
                val pid = Regex("\"pid\":(\\d+)").find(txt)?.groupValues?.get(1)
                "另一个 ATVSX 服务${pid?.let { "（pid $it）" } ?: ""}占用此端口：可能是共存版或旧进程。若要同时运行，请在首页「连接端口」修改本版本端口"
            } else "别的程序在用这个端口：请在首页「连接端口」修改本版本端口，再重新复制接入配置"
        }
    } catch (e: java.net.SocketTimeoutException) {
        "占用端口的服务未及时响应；可等待重试，或在首页「连接端口」为本版本选择其他端口"
    } catch (e: Exception) {
        "端口刚刚被放开"
    }

    @Synchronized fun stop() {
        bridge.clear()
        RenderStudio.stopLocal()
        listenerGeneration.invalidate()
        retry?.interrupt(); retry = null
        runCatching { server?.close() }; server = null
        tailWatch?.interrupt(); tailWatch = null
        runCatching { tailServer?.close() }; tailServer = null; tailAddress = null
    }

    /**
     * Other devices, off by default: listen ALSO on this phone's Tailscale address (100.64.0.0/10), never on Wi-Fi / mobile
     * interfaces. Only devices in the user's own tailnet can reach it, over WireGuard. The address can appear or change
     * (Tailscale started later), so it is checked every 20 s.
     */
    private fun startTailnet(port: Int, generation: Long) {
        tailWatch = Thread({
            while (!Thread.currentThread().isInterrupted && listenerGeneration.isCurrent(generation)) {
                val want = tailnetAddress()
                synchronized(this@ApiServer) {
                    if (!listenerGeneration.isCurrent(generation) || Thread.currentThread().isInterrupted) return@Thread
                    if (want?.hostAddress != tailAddress) {
                        runCatching { tailServer?.close() }; tailServer = null; tailAddress = null
                        if (want != null) runCatching {
                            val ss = ServerSocket(port, 50, want).apply { reuseAddress = true }
                            tailServer = ss; tailAddress = want.hostAddress
                            AppLogger.info(TAG, "also listening on tailnet ${want.hostAddress}:$port")
                            Thread({ acceptLoop(ss) }, "vscreen-http-tail").apply { isDaemon = true }.start()
                        }.onFailure { AppLogger.warning(TAG, "tailnet bind: ${it.message}") }
                    }
                }
                try { Thread.sleep(20_000) } catch (_: InterruptedException) { break }
            }
        }, "vscreen-tailnet-watch").apply { isDaemon = true }.also { it.start() }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = try { ss.accept() } catch (e: SocketException) { break } catch (e: Exception) { continue }
            pool.execute { serve(s) }
        }
    }

    // ── HTTP ──────────────────────────────────────────────────────────────

    class Req(val method: String, val path: String, val query: Map<String, List<String>>, val headers: Map<String, String>, val body: ByteArray) {
        /** Who connected: loopback (this phone) or a tailnet peer. */
        @Volatile var peer: InetAddress? = null
        /** 1.1.6: forwarded by the built-in Tailscale node (loopback + its secret). */
        val viaBuiltinTailnet: Boolean get() = peer?.isLoopbackAddress == true &&
            headers["x-vscreen-tailnet"]?.let { constTimeEq(it, com.kilon.agentvscreen.host.Tailnet.secret) } == true
        /** Who is calling, for the app's "last caller" line. */
        val caller: String get() = when {
            viaBuiltinTailnet -> "Tailscale：" + (headers["x-vscreen-peer"] ?: "?")
            peer?.isLoopbackAddress == false -> "Tailscale：" + peer?.hostAddress
            else -> "本机"
        }
        fun q(k: String) = query[k]?.firstOrNull()
        val bodyText: String get() = String(body, Charsets.UTF_8)
    }
    class Resp(val status: Int, val type: String, val body: ByteArray, val headers: Map<String, String> = emptyMap()) {
        companion object {
            fun json(o: Any, status: Int = 200, headers: Map<String, String> = emptyMap()) =
                Resp(status, "application/json; charset=utf-8", o.toString().toByteArray(), headers)
            fun text(t: String, status: Int = 200, headers: Map<String, String> = emptyMap()) =
                Resp(status, "text/plain; charset=utf-8", t.toByteArray(), headers)
            fun err(status: Int, code: String, msg: String) = json(JSONObject().put("ok", false).put("code", code).put("error", msg), status)
        }
    }

    private fun serve(s: Socket) {
        s.use { sock ->
            runCatching {
                sock.soTimeout = 30_000
                val inp = BufferedInputStream(sock.getInputStream())
                val req = read(inp) ?: return
                req.peer = sock.inetAddress
                sock.soTimeout = 0 // a command (act --watch, events --wait) may take minutes
                val resp = try { route(req) } catch (t: Throwable) {
                    AppLogger.warning(TAG, "route ${req.path}: ${t.javaClass.simpleName}: ${t.message}")
                    Resp.err(500, "INTERNAL_ERROR", "${t.javaClass.simpleName}: ${t.message}")
                }
                write(sock.getOutputStream(), resp)
            }.onFailure { if (it !is SocketException) AppLogger.warning(TAG, "serve: ${it.message}") }
        }
    }

    private fun read(inp: InputStream): Req? {
        val head = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = inp.read(); if (b < 0) return null
            head.write(b); last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (head.size() > 32_768) return null
        }
        val lines = head.toString("UTF-8").split("\r\n")
        val parts = lines.first().split(" ")
        if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        for (l in lines.drop(1)) { val i = l.indexOf(':'); if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim() }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len < 0 || len > (if (parts[1].substringBefore('?') == "/v1/designs") 65536 else 4_000_000)) return null
        val body = ByteArray(len)
        var off = 0
        while (off < len) { val n = inp.read(body, off, len - off); if (n < 0) return null; off += n }
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = parseForm(target.substringAfter('?', ""))
        return Req(parts[0].uppercase(), path, query, headers, body)
    }

    private fun write(out: OutputStream, r: Resp) {
        val reason = when (r.status) { 200 -> "OK"; 202 -> "Accepted"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; else -> "Error" }
        val sb = StringBuilder("HTTP/1.1 ${r.status} $reason\r\nContent-Type: ${r.type}\r\nContent-Length: ${r.body.size}\r\nConnection: close\r\nCache-Control: no-store\r\nX-VScreen-Version: ${BuildConfig.VERSION_NAME}\r\n")
        r.headers.forEach { (k, v) -> sb.append(k).append(": ").append(v.replace("\r", "").replace("\n", " ")).append("\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray()); out.write(r.body); out.flush()
    }

    // ── routing ───────────────────────────────────────────────────────────

    private fun route(r: Req): Resp {
        // No browser may drive the phone (CSRF / DNS rebinding): only local hosts, no Origin.
        val host = r.headers["host"]?.substringBefore(':')?.lowercase()
        val remote = r.peer?.let { !it.isLoopbackAddress } == true
        if (r.viaBuiltinTailnet) {
            // 1.1.6: forwarded by our own Tailscale node (it alone knows the secret). The caller must still name the
            // node by its tailnet address or name, so a web page cannot rebind a hostname onto it.
            if (!com.kilon.agentvscreen.host.Tailnet.status.value.loggedIn) return Resp.err(403, "NOT_ALLOWED", "内置 Tailscale 没有登录")
            if (host != null && host !in com.kilon.agentvscreen.host.Tailnet.hostNames() && !host.endsWith(".ts.net")) return Resp.err(403, "BAD_HOST", "用这台手机的 Tailscale 地址或名字访问")
        } else if (remote) {
            // Only a tailnet peer reaches this (the socket is bound to the Tailscale address); it must still name us by
            // that address or a MagicDNS name, so a web page cannot rebind a hostname onto us.
            if (!ApiConfig.tailnet || !isTailnet(r.peer)) return Resp.err(403, "NOT_ALLOWED", "其它设备访问没有打开")
            if (host != null && host != tailAddress && !host.endsWith(".ts.net")) return Resp.err(403, "BAD_HOST", "用本机的 Tailscale 地址访问")
        } else if (host != null && host !in setOf("127.0.0.1", "localhost", "[::1]")) return Resp.err(403, "BAD_HOST", "只接受 127.0.0.1 / localhost")
        if (r.headers["origin"].let { it != null && it != "null" }) return Resp.err(403, "BROWSER_REFUSED", "不接受网页发起的请求")
        requests++
        when (r.path) {
            "/", "/v1/ping" -> return Resp.json(JSONObject().put("ok", true).put("app", "agent-vscreen")
                .put("version", BuildConfig.VERSION_NAME).put("code", BuildConfig.VERSION_CODE).put("pid", android.os.Process.myPid())
                .put("endpoints", JSONArray(listOf("/v1/run", "/v1/shot/<name>", "/v1/events", "/v1/help", "/mcp", "/cli"))))
            "/v1/help" -> return Resp.text(VScreenOffloadHandler.HELP + "\n" + TaskGuide.topics + "\n")
            "/cli" -> { if (r.q("via") == "install") AgentLedger.installed(); return Resp.text(cliScript()) }
            "/skill" -> return Resp.text(AgentGuide.skill())
            "/memory" -> return Resp.text(AgentGuide.memory() + "\n")
        }
        if (!authorized(r)) return Resp.err(401, "BAD_TOKEN", "缺少或错误的令牌：在 ATVSX 里复制接入命令/令牌（Authorization: Bearer <令牌>）")
        lastClient = r.headers["user-agent"]?.take(60)
        lastCaller = r.caller
        return when {
            r.path == "/v1/node-transfer" -> transfer(r)
            r.path == "/v1/designs" -> if (r.method == "POST") {
                val res = designCommand(listOf("design-submit", r.bodyText), sessionOf(r))
                Resp.json(JSONObject(res.output), if (res.exitCode == 0) 200 else 400)
            } else Resp.err(405, "METHOD", "POST")
            r.path == "/v1/run" -> if (r.method == "POST") run(r) else Resp.err(405, "METHOD", "POST")
            r.path.startsWith("/v1/shot/") -> shot(r.path.removePrefix("/v1/shot/"))
            r.path == "/v1/events" -> events(r)
            r.path == "/mcp" -> if (r.method == "POST") Mcp.handle(this, r) else Resp(405, "text/plain", "MCP: POST JSON-RPC (no SSE stream)".toByteArray(), mapOf("Allow" to "POST"))
            else -> Resp.err(404, "NOT_FOUND", r.path)
        }
    }

    private val bridge = ExportBridge { android.os.SystemClock.elapsedRealtime() }
    private val receiving = java.util.concurrent.Semaphore(1)
    private fun transfer(r: Req): Resp {
        fun denied() = Resp.err(403, "TRANSFER_DENIED", "No active local export")
        val sid = r.headers["x-vscreen-session"] ?: return denied()
        if (r.method != "POST" || r.peer?.isLoopbackAddress != true || r.viaBuiltinTailnet ||
            "x-vscreen-tailnet" in r.headers || "origin" in r.headers || !ExportBridge.named(sid) ||
            !r.headers["authorization"].orEmpty().startsWith("Bearer ") || r.query.isNotEmpty() ||
            r.body.size !in 1..1024) return denied()
        if (!receiving.tryAcquire()) return Resp.err(409, "BUSY", "Retry later")
        try {
            val req = JSONObject(r.bodyText)
            val ticket = req.optString("ticket")
            when (req.getString("op")) {
                "node-export" -> {
                    val args = mutableListOf("node-export", req.getString("ref"))
                    if (req.has("expected")) args.add(req.getString("expected"))
                    val reply = NodeContent.run(ctx, sid, args, bridge)
                    return Resp.json(JSONObject(reply.output), if (reply.exitCode == 0) 200 else 400)
                }
                "close" -> { bridge.revoke(ticket, sid); return Resp.json(JSONObject().put("ok", true)) }
                "read" -> {
                    val offset = req.getString("offset").toIntOrNull() ?: return denied()
                    val block = bridge.read(ticket, sid, offset) { scope ->
                        val d = BridgeOp.acquireExistingOwned(sid)
                        val s = BridgeOp.state.value
                        !s.userStopped && !s.idle && s.takeoverSessionId == null && s.ownerSessionId == sid &&
                            d.generation == scope.generation && d.displayId == scope.display &&
                            com.kilon.agentvscreen.cmd.FrameProbe.readable(scope.pkg) &&
                            com.kilon.agentvscreen.core.VScreenShell.topPackage(d.displayId) == scope.pkg
                    } ?: return denied()
                    return Resp(200, "application/octet-stream", block)
                }
                else -> return denied()
            }
        } catch (_: Exception) { return denied() }
        finally { receiving.release() }
    }

    private fun authorized(r: Req): Boolean {
        val t = ApiConfig.token
        if (t.isEmpty()) return false
        val given = r.headers["authorization"]?.removePrefix("Bearer ")?.trim() ?: r.headers["x-vscreen-token"] ?: r.q("token")
        return given != null && constEq(given, t)
    }

    private fun constEq(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var d = 0; for (i in a.indices) d = d or (a[i].code xor b[i].code); return d == 0
    }

    internal fun validRequestSession(argv: List<String>, r: Req, json: JSONObject?): Boolean {
        val raw = if (json?.has("session") == true) json.opt("session") as? String
            else r.headers["x-vscreen-session"] ?: r.q("session")
        return com.kilon.agentvscreen.core.DisplayGuard.sessionValid(
            if (argv.any { it.startsWith("--work") } || com.kilon.agentvscreen.core.LitNav.explicit(argv) || argv.firstOrNull() in setOf(com.kilon.agentvscreen.core.LitSearchPolicy.VERB, com.kilon.agentvscreen.core.LitSearchQa.VERB)) "lit-launch-test" else argv.firstOrNull(), raw)
    }
    fun sessionOf(r: Req, json: JSONObject? = null): String =
        (json?.optString("session")?.takeIf { it.isNotBlank() } ?: r.headers["x-vscreen-session"] ?: r.q("session"))
            ?.trim()?.take(64)?.replace(Regex("[^A-Za-z0-9_.:-]"), "_")?.takeIf { it.isNotEmpty() } ?: VScreenOffloadHandler.DEFAULT_SESSION

    /** Run one command for [session]: the caller's turn is open while it runs and for the quiet window after. */
    internal fun renderContext(): Context = ctx.applicationContext

    private val relayWaitSlots = java.util.concurrent.Semaphore(8)
    private fun queueReply(session:String,args:List<String>): JSONObject {
        val op = com.kilon.agentvscreen.core.BackgroundOperation
        if (args.firstOrNull()!="wait") return op.relayCommand(session,args)
        val seconds=args.getOrNull(1)?.toIntOrNull() ?: if(args.size==1) 15 else 0
        if(seconds !in 1..20 || args.size>2) return JSONObject().put("ok",false).put("code","WAIT_1_TO_20")
        if(!relayWaitSlots.tryAcquire())return JSONObject().put("ok",false).put("code","WAIT_BUSY")
        try {
            val end=android.os.SystemClock.elapsedRealtime()+seconds*1000L
            val initial=op.relayCommand(session,emptyList())
            var current=initial
            while(current.optInt("position")>0 && current.optString("state") in setOf("queued","busy")) {
                val left=end-android.os.SystemClock.elapsedRealtime()
                if(left<=0)return current.put("timedOut",true)
                Thread.sleep(minOf(left,500L))
                current=op.relayCommand(session,emptyList())
                if(current.optString("untrustedReply")!=initial.optString("untrustedReply") || current.optInt("position")!=initial.optInt("position") || current.optLong("etaSeconds")>initial.optLong("etaSeconds"))break
            }
            return current
        } finally { relayWaitSlots.release() }
    }

    private fun litReply(result: JSONObject): NativeOffloadResult {
        val ok = result.optBoolean("ok")
        result.put("authorization_notice", LitAdvice.notice).put("grants_authorization", false)
            .put("fallback_allowed", false)
        val hint = when {
            result.optString("code")=="LOCAL_APP_CONSENT_REQUIRED" -> "先释放自建空屏。用户在 ATVSX 选应用中搜索完整包名并授权亮屏操作，再预检；见 help work。"
            result.optString("code")=="CLEAR_FIRST" -> "先用同会话 act clear 加原 act_suffix 核对并清空原搜索框。"
            !ok && result.optBoolean("clear_attempted") ->
                "已尝试清空，未能确认原框为空；画面为空也不算通过。停止，请人工核对，勿重写、重清、关闭或降级。"
            !ok && result.optBoolean("write_attempted") ->
                "已尝试写入，尚未尝试清空。停止，请人工检查残留，勿重试或自动补清。"
            !ok && result.optBoolean("may_remain") -> "可能有残留，请人工检查；停止，勿重试。"
            !ok && result.optBoolean("dispatch_attempted") -> "已尝试派发，停止，人工核对结果；勿重试或降级。"
            !ok -> LitAdvice.hint(result.optString("code"))
            result.optString("mode")=="work" -> if (result.optBoolean("clear_required")) "仅可清空本次原框；见 help work" else "亮屏工作模式，逐步核对，见 help work。接受不等于页面变化。"
            result.optBoolean("restore_available") -> "仅获明确许可后，同会话 30 秒内按 restore_step 一次。"
            (result.optJSONArray("next_steps")?.length() ?: 0) > 0 -> "仅执行已明确授权的一项 next_steps，同会话 30 秒内一次，不串联。"
            else -> "本步结束，勿自行追加动作。见 help lit。"
        }
        return NativeOffloadResult(if (ok) 0 else 1, result.put("next_hint", hint).toString())
    }

    fun exec(argv: List<String>, session: String): NativeOffloadResult {
        if (argv.firstOrNull() in setOf("act","launch") && argv.any { it.startsWith("--work") }) {
            return litReply(if (argv.first()=="act") BridgeOp.workAction(session,argv) else BridgeOp.workLaunch(session,argv))
        }
        if (argv.firstOrNull() == "act" && (com.kilon.agentvscreen.core.LitNav.explicit(argv) || (argv.size > 1 && BridgeOp.litAttemptActive()))) {
            val result = BridgeOp.litAct(session, argv).put("fallback_allowed", false)
            return litReply(result)
        }
        TaskGuide.lookup(argv)?.let { return NativeOffloadResult(0, it + "\n") }
        if (argv == listOf("help", "all")) return NativeOffloadResult(0, VScreenOffloadHandler.HELP + "\n" + TaskGuide.topics + "\n")
        if (argv.firstOrNull() in setOf("design-capture", "design-submit", "design-review")) return designCommand(argv, session)
        if (argv == listOf("help", "design")) return NativeOffloadResult(0, DESIGN_HELP + "\n")
        if (argv.firstOrNull()=="queue") {
            val reply=queueReply(session, argv.drop(1))
            return NativeOffloadResult(if(reply.optBoolean("ok")) 0 else 1,reply.toString())
        }
        if (argv.firstOrNull() in setOf("frame-info", "frame-watch"))
            return com.kilon.agentvscreen.cmd.FrameProbe.run(session, argv)
        if (argv.firstOrNull() in com.kilon.agentvscreen.cmd.NodeContent.commands)
            return com.kilon.agentvscreen.cmd.NodeContent.run(ctx, session, argv)
        if (argv == listOf("capabilities")) return NativeOffloadResult(0,
            JSONObject().put("ok", true).put("data", com.kilon.agentvscreen.cmd.ScopedDump.capabilities()).toString() + "\n")
        if (argv.firstOrNull() == com.kilon.agentvscreen.core.LitSearchQa.VERB) {
            val result = BridgeOp.litSearchField(session, argv)
            return litReply(result)
        }
        if (argv.firstOrNull() == com.kilon.agentvscreen.core.LitSearchPolicy.VERB) {
            val result = BridgeOp.litSearchClick(session, argv)
            return litReply(result)
        }
        if (argv.firstOrNull() == "lit-launch-test" ||
            (argv.firstOrNull() == "launch" && argv.any { it.startsWith("--lit") })) {
            val args = if (argv.first() == "launch") com.kilon.agentvscreen.core.LitPolicy.normalize(argv) else argv
            val result = BridgeOp.litLaunchTest(session, args, fromLitOnly = argv.first() == "launch")
            return litReply(result)
        }
        if (TaskGuide.outsideTurn(argv)) return handler.handle(NativeOffloadRequest(listOf("vscreen")+argv,session))
        if (argv.firstOrNull() in setOf("connection-status", "connect", "reconnect", "display-diagnostics", "screen-preflight")) {
            fun denied(code:String, stage:String? = null) = NativeOffloadResult(1, JSONObject()
                .put("next_hint", if (code == "INVALID_ARGS") "停止，按 help preflight 核对格式。" else LitAdvice.hint(code))
                .put("authorization_notice", LitAdvice.notice).put("ok",false).put("code",code).put("stage",stage ?: code).put("next",if (code == "NOT_CONNECTED") "connection-status" else "help preflight")
                .put("app_launched",false).put("fallback_allowed",false).put("runtime_verified",false).toString())
            if (session == "default" || session.isBlank()) return denied("NAMED_SESSION_REQUIRED")
            if (argv.first() != "screen-preflight") {
                if (argv.size != 1) return denied("INVALID_ARGS")
                return try {
                    val info = when (argv.first()) {
                        "connection-status" -> BridgeOp.connectionInfo(session)
                        "display-diagnostics" -> BridgeOp.checkOnly(session, diagnostics = true).also { report ->
                            fun totals(stats: DisplayCallStats): JSONObject {
                                val t = stats.snapshot()
                                return JSONObject().put("count", t.count).put("failures", t.failures)
                                    .put("total_ns", t.totalNs)
                            }
                            report.put("process_calls", JSONObject()
                                .put("GROUP_INFO", totals(DisplayCallMetrics.group))
                                .put("ROUTE_SNAPSHOT", totals(DisplayCallMetrics.route)))
                        }
                        else -> BridgeOp.connectOnly(session)
                    }
                    NativeOffloadResult(0, JSONObject().put("ok",true).put("data",info).toString())
                } catch (e: BridgeOp.ActionError) { denied(e.code) }
                catch (_: Exception) { denied("CONNECT_CHECK_FAILED") }
            }
            val opts = argv.drop(1)
            if (!com.kilon.agentvscreen.core.DisplayGuard.valid(opts)) return denied("INVALID_ARGS")
            val orientation = when { "--portrait" in opts -> false; "--landscape" in opts -> true; else -> null }
            return try {
                val report = if (opts == listOf("--check-only")) BridgeOp.checkOnly(session) else BridgeOp.preflight(session, orientation)
                report.put("authorization_notice", LitAdvice.notice).put("grants_authorization", false)
                    .put("next_hint", "同会话 display-diagnostics 核对实例和显示组；预检不证明 strict 就绪，不自动转 lit。")
                NativeOffloadResult(0, JSONObject().put("ok",true).put("data",report).toString())
            } catch (e: BridgeOp.ActionError) { denied(e.code, if (e.code in setOf("SERVICE_LIST_FAILED", "STRICT_CREATE_FAILED")) e.message else null) }
            catch (_: Exception) { denied("PREFLIGHT_FAILED") }
        }
        val fresh = AgentLedger.call()
        // 1.1.6: two words that need no screen. `guide` = the short usage; `remembered <where>` = the agent reports
        // where it saved its note (the app shows it to the user).
        when (argv.firstOrNull()) {
            null, "guide" -> return NativeOffloadResult(0, AgentGuide.guide())
            "remembered" -> {
                val where = argv.drop(1).joinToString(" ").trim()
                if (where.isEmpty()) return NativeOffloadResult(2, "用法：vscreen remembered \"<你把说明存在了哪里>\"（例如：长期记忆 / skills/agent-vscreen）\n")
                AgentLedger.remembered(where)
                return NativeOffloadResult(0, "已记录：你说把 ATVSX 的说明存在了「${where.take(80)}」。App 首页会显示给用户。以后的新对话里，要操作手机应用时用 vscreen（不知道怎么用就先 vscreen guide）。\n")
            }
        }
        com.kilon.agentvscreen.host.A11yHeal.maybeHeal(ctx, "command")
        Turns.begin(session)
        try {
            val raw = handler.handle(NativeOffloadRequest(listOf("vscreen") + argv, session))
            val op = com.kilon.agentvscreen.core.BackgroundOperation
            val waiting=if (argv.firstOrNull() in setOf("act","launch","claim") && op.state.value.ownerSessionId==session && !raw.output.trimStart().startsWith("{")) op.queueCount() else 0
            val res=if(waiting>0) raw.copy(output=raw.output+"\n【协作】$waiting 个会话等候，queue status 查看；queue eta 60 回复，完成后 done。") else raw
            // First call after a long silence (likely a new conversation): one line pointing at the short usage.
            if (!fresh || argv.first() in setOf("help", "dump")) return res
            return res.copy(output = res.output.trimEnd() + "\n\n（ATVSX：用法速查 `vscreen guide`；完整说明 `vscreen help all`。）\n")
        }
        finally { Turns.end(session) }
    }

    /** Picture URLs use the address the caller used (this phone: 127.0.0.1; a tailnet peer: our tailnet address). */
    fun shotUrl(name: String, r: Req? = null): String {
        val h = r?.headers?.get("host")?.takeIf { (r.peer?.isLoopbackAddress == false || r.viaBuiltinTailnet) && it.isNotBlank() }
        return (if (h != null) "http://$h" else ApiConfig.baseUrl) + "/v1/shot/$name"
    }

    private fun run(r: Req): Resp {
        val ct = r.headers["content-type"].orEmpty()
        var json: JSONObject? = null
        val argv: List<String> = when {
            ct.startsWith("application/x-www-form-urlencoded") -> parseForm(r.bodyText)["a"].orEmpty()
            else -> {
                json = runCatching { JSONObject(r.bodyText.ifBlank { "{}" }) }.getOrElse { return Resp.err(400, "BAD_JSON", "body 要是 JSON：{\"args\":[\"act\",\"tap 搜索\"]} 或 {\"cmd\":\"act \\\"tap 搜索\\\"\"}") }
                json.optJSONArray("args")?.let { a -> (0 until a.length()).map { a.optString(it) } }
                    ?: json.optString("cmd").takeIf { it.isNotBlank() }?.let { splitCommand(it) } ?: emptyList()
            }
        }
        if (!validRequestSession(argv, r, json)) return Resp.err(400, "NAMED_SESSION_REQUIRED", LitAdvice.session)
        val session = sessionOf(r, json)
        val res = exec(argv, session)
        val shots = if (argv.firstOrNull() in setOf("queue", "design-capture", "design-submit", "design-review", "dump", "node-watch", "node-list", "node-text", "node-export")) emptyList() else ShotStore.refs(res.output)
        val textWithUrls = if (shots.isEmpty()) res.output else ShotStore.IN_TEXT.replace(res.output) { shotUrl(it.groupValues[1], r) }
        // 1.1: a command whose output is JSON (status, --json) is also given parsed as `data`, and its own "ok": false
        // makes the exit non-zero; an error's code is given as `code` — callers never parse text to know the outcome.
        val data = textWithUrls.trim().takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
        val exit = if (res.exitCode == 0 && data?.optBoolean("ok", true) == false) 1 else res.exitCode
        val code = responseError(exit, data, textWithUrls)
        val headers = mapOf("X-VScreen-Exit" to exit.toString(), "X-VScreen-Images" to shots.joinToString(","), "X-VScreen-Session" to session) +
            (code?.let { mapOf("X-VScreen-Code" to it) } ?: emptyMap())
        return if (r.q("format") == "text" || r.headers["accept"]?.startsWith("text/plain") == true) Resp.text(textWithUrls, 200, headers)
        else Resp.json(JSONObject().put("ok", exit == 0).put("exit", exit).put("code", code ?: JSONObject.NULL).put("session", session)
            .put("text", textWithUrls).put("data", data ?: JSONObject.NULL)
            .put("images", JSONArray(shots.map { JSONObject().put("name", it).put("url", shotUrl(it, r)) })), 200, headers)
    }

    private fun shot(name: String): Resp {
        val f = ShotStore.file(ctx, name) ?: return Resp.err(404, "NO_SHOT", "没有这张图（只保留最近 300 张）：$name")
        return Resp(200, "image/jpeg", f.readBytes())
    }

    private fun events(r: Req): Resp {
        val wait = r.q("wait")?.let { com.kilon.agentvscreen.cmd.VScreenOptions.durationMs(it) } ?: 0L
        val evs = EventHub.take(sessionOf(r), wait)
        return Resp.json(JSONObject().put("ok", true).put("events", JSONArray(evs)))
    }

    private var cliCache: String? = null
    private fun cliScript(): String = cliCache ?: ctx.assets.open("cli/vscreen.sh").bufferedReader().readText()
        .replace("@@PORT@@", ApiConfig.port.toString()).replace("@@VERSION@@", BuildConfig.VERSION_NAME)

    companion object {
        fun constTimeEq(a: String, b: String): Boolean {
            if (a.length != b.length) return false
            var d = 0; for (i in a.indices) d = d or (a[i].code xor b[i].code); return d == 0
        }

        /** Tailscale hands out 100.64.0.0/10 (CGNAT) addresses. */
        fun isTailnet(a: InetAddress?): Boolean {
            val b = (a as? java.net.Inet4Address)?.address ?: return false
            return (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64
        }

        /** This phone's tailnet address, if Tailscale is connected. */
        fun tailnetAddress(): InetAddress? = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp }
                .flatMap { it.inetAddresses.toList() }.firstOrNull { isTailnet(it) }
        }.getOrNull()

        private val ERR_CODE = Regex("【错误】\\s*([A-Z][A-Z_]{2,})")
        internal fun responseError(exit: Int, data: JSONObject?, text: String): String? = when {
            exit == 0 -> null
            data != null -> (data.opt("code") as? String)?.takeIf { it.matches(Regex("[A-Z][A-Z0-9_]{0,79}")) }
            else -> ERR_CODE.find(text)?.groupValues?.get(1)
        }
        fun parseForm(s: String): Map<String, List<String>> {
            if (s.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, MutableList<String>>()
            for (kv in s.split('&')) {
                if (kv.isEmpty()) continue
                val k = URLDecoder.decode(kv.substringBefore('='), "UTF-8")
                val v = URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8")
                out.getOrPut(k) { ArrayList() } += v
            }
            return out
        }

        /** Shell-like split: spaces separate, "…" and '…' group, backslash escapes inside "…" and outside quotes. */
        fun splitCommand(s: String): List<String> {
            val out = ArrayList<String>(); val cur = StringBuilder(); var inTok = false
            var i = 0; var q: Char? = null
            while (i < s.length) {
                val c = s[i]
                when {
                    q == '\'' -> if (c == '\'') q = null else cur.append(c)
                    q == '"' -> when {
                        c == '"' -> q = null
                        c == '\\' && i + 1 < s.length && s[i + 1] in "\"\\$`" -> { cur.append(s[i + 1]); i++ }
                        else -> cur.append(c)
                    }
                    c == '"' || c == '\'' -> { q = c; inTok = true }
                    c == '\\' && i + 1 < s.length -> { cur.append(s[i + 1]); i++; inTok = true }
                    c.isWhitespace() -> { if (inTok) { out += cur.toString(); cur.clear(); inTok = false } }
                    else -> { cur.append(c); inTok = true }
                }
                i++
            }
            if (inTok) out += cur.toString()
            return out.let { if (it.firstOrNull() == "vscreen") it.drop(1) else it }
        }
    }
}
