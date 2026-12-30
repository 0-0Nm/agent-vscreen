package com.kilon.agentvscreen.core

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import com.kilon.agentvscreen.host.VScreenAccessibilityService
import com.kilon.agentvscreen.host.AppLogger
import com.kilon.agentvscreen.host.ShizukuManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [vscreen] 后台操作 — the coordinator behind Settings › 会话 › 后台操作,
 * the in-chat preview window and the `vscreen` agent command.
 *
 * Rules this object enforces in code (not in the prompt):
 *  - Switching the feature on does NOT connect, and never grants Shizuku,
 *    accessibility or wireless debugging by itself.
 *  - While the feature is off, not connected, or the connection failed,
 *    every action is refused. Nothing ever falls back to the main screen.
 *  - One background screen at a time, owned by one chat session. Another
 *    session gets BUSY instead of sharing it.
 *  - Every action names the screen generation it was planned against, so a
 *    late action from a finished task cannot land on a newer screen.
 *  - When the user takes over (接管), agent actions wait; after the user
 *    hands back, the agent must read the screen again before acting.
 *  - A normal task end does NOT destroy the screen: it stays (with the app
 *    and the page it was on) for [IDLE_TTL_MS] so the next turn can pick up
 *    where this one stopped. After that idle time it is released; the
 *    connection is kept either way. Another session that needs the screen
 *    while it only idles takes it over. 停止并释放, turning the feature
 *    off, or a connection failure require an explicit reconnect.
 */
object BackgroundOperation {
    private const val TAG = "BackgroundOperation"
    private const val PREFS = "vscreen_background_operation"
    private const val K_ENABLED = "enabled"
    private const val K_PREVIEW = "show_preview"
    private const val K_VISION = "vision_enabled"
    private const val K_ACCURATE_OCR = "accurate_ocr_enabled"
    private const val K_RECORDING = "recording_enabled"
    private const val K_WIN_SCALE = "window_scale"
    private const val K_WIN_RIGHT = "window_right"
    private const val K_WIN_Y = "window_y_fraction"
    private const val K_SCREEN_SIZE = "screen_size"

    /** How long a screen survives with no task using it. */
    const val IDLE_TTL_MS = 10 * 60_000L

    enum class Connection { DISCONNECTED, CONNECTING, READY, ERROR }

    enum class Privilege { NOT_INSTALLED, NOT_RUNNING, NOT_AUTHORIZED, READY }

    data class State(
        val enabled: Boolean = false,
        val showPreview: Boolean = true,
        /** 视觉模型: look / tap --vision may send background-screen frames to a multimodal model. */
        val vision: Boolean = true,
        /** 精确 OCR: read / tap --text use PP-OCRv6 (on-device); ML Kit stays for fast paths. */
        val accurateOcr: Boolean = true,
        /** 后台录屏 (v42): keep a recording track of the background screen for `rewind` (deleted on release). */
        val recording: Boolean = true,
        val connection: Connection = Connection.DISCONNECTED,
        val connectionError: String? = null,
        /** True after 停止并释放 / feature off / failure: the agent may not auto-connect. */
        val needsExplicitReconnect: Boolean = false,
        val displayId: Int? = null,
        val generation: Long = 0,
        val ownerSessionId: String? = null,
        val privilege: Privilege = Privilege.NOT_INSTALLED,
        val accessibilityConnected: Boolean = false,
        val screenWidth: Int = 0,
        val screenHeight: Int = 0,
        val screenDpi: Int = 0,
        /** Session whose user currently holds the screen (接管), or null. */
        val takeoverSessionId: String? = null,
        /** An agent action is executing right now (drives the 操作中 badge). */
        val operating: Boolean = false,
        /** v27: what the agent is doing right now (shown on the preview badge, like a window title). */
        val action: String? = null,
        /** The owning chat's turn has ended: the screen only idles until the TTL (the window collapses). */
        val idle: Boolean = false,
        /** v21: the idle screen is paused (display off, apps stopped) to save power; any command wakes it. */
        val powerSaving: Boolean = false,
        val note: String? = null,
        /** 1.1: the user pressed Stop on the window: every agent action is refused until the user hands back. */
        val userStopped: Boolean = false,
        /** 1.1.6: when the user pressed Stop (wall-clock ms; 0 = not stopped). Shown to the agent and in the notification. */
        val stoppedAt: Long = 0L,
        /**
         * 1.1.6: the user closed the floating window with × while the AI was still working. Hiding the window is only
         * about the user's view: it never stops or locks the AI. The window comes back with the agent's next turn, or
         * from the notification (显示小窗).
         */
        val windowHidden: Boolean = false,
        /** 1.1: what the agent says it is doing (`vscreen title`), shown on the window's pill; cleared with the turn. */
        val agentTitle: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var appContext: Context? = null
    private lateinit var prefs: SharedPreferences
    private val lock = Any()
    @Volatile private var display: VScreenDisplay? = null

    private val relay = DisplayRelay { SystemClock.elapsedRealtime() }
    private fun syncRelay() {
        val s = _state.value
        val valid = display?.takeUnless { it.released }
        val available = ManualDisplayPolicy.canOffer(valid != null && valid.displayId==s.displayId && valid.generation==s.generation,
            s.userStopped, s.takeoverSessionId!=null, holds>0 || inspectorViewing(), s.operating,
            s.idle && !tasks.containsKey(s.ownerSessionId))
        relay.sync(valid?.displayId, s.generation, available)
        // Detach the former owner so a new turn cannot renew its lease ahead of the queue.
        if (available && relay.reserved() != null && s.ownerSessionId != null) {
            _state.update { it.copy(ownerSessionId = null, agentTitle = null) }
        }
    }
    internal fun queueCount(): Int = synchronized(lock) { syncRelay(); relay.count() }
    internal fun queueHint(): String = synchronized(lock) {
        syncRelay()
        when {
            relay.count()==0 -> ""
            relay.reserved()!=null -> "已为队首保留 ${relay.remaining()} 秒 · ${relay.count()} 个会话"
            relay.etaLeft()>0 -> "${relay.count()} 个会话等待 · 预计 ${relay.etaLeft()} 秒"
            else -> "${relay.count()} 个会话等待 · 自动排队"
        }
    }
    internal fun relayCommand(sid:String, args:List<String>): org.json.JSONObject = synchronized(lock) {
        syncRelay()
        val s = _state.value
        val own = s.ownerSessionId == sid && !s.idle && !manuallyOpened()
        val verb = args.firstOrNull() ?: "status"
        fun note(from:Int) = args.drop(from).joinToString(" ").take(100).filterNot { it.isISOControl() }.replace("vscreen-shot:", "[ref]")
        fun err(code:String) = org.json.JSONObject().put("ok",false).put("code",code)
        when(verb){
            "request" -> {
                if(s.displayId==null) return@synchronized err("NO_DISPLAY")
                if(s.userStopped) return@synchronized err("USER_STOPPED")
                if(!own && !relay.request(sid,note(1))) return@synchronized err("QUEUE_FULL")
            }
            "eta" -> {
                val n=args.getOrNull(1)?.toIntOrNull() ?: 0
                if(!own || s.userStopped || s.takeoverSessionId!=null) return@synchronized err("NOT_OWNER")
                if(n !in 1..900 || relay.count()==0) return@synchronized err("NEED_QUEUE_AND_1_TO_900_SECONDS")
                relay.eta(n,note(2))
            }
            "cancel" -> relay.cancel(sid)
            "status" -> Unit
            else -> return@synchronized err("USE_QUEUE_REQUEST_STATUS_ETA_CANCEL")
        }
        syncRelay()
        val pos=relay.position(sid)
        val state=when {
            s.displayId==null -> "no_display"
            s.userStopped -> "stopped"
            s.takeoverSessionId!=null || manuallyOpened() -> "human_control"
            holds>0 || s.operating || inspectorViewing() -> "busy"
            own -> "owned"
            relay.reserved()==sid -> "ready"
            pos>0 -> "queued"
            relay.reserved()!=null -> "reserved"
            s.idle -> "idle"
            else -> "busy"
        }
        org.json.JSONObject().put("ok",true).put("state",state).put("waiting",relay.count())
            .put("position",pos).put("etaSeconds",relay.etaLeft()).put("reservedSeconds",relay.remaining())
            .put("generation",s.generation).put("displayId",s.displayId ?: org.json.JSONObject.NULL)
            .also { obj ->
                if(own) relay.head()?.let { obj.put("firstRequest",it.id).put("untrustedNote",it.note) }
                if(pos==1)obj.put("untrustedReply",relay.reply())
                if(state=="ready") obj.put("next","claim")
            }
    }

    /** Per-session task bookkeeping (re-read gate). */
    private class TaskInfo(
        val sessionId: String,
        @Volatile var rereadRequired: Boolean = false,
        /** Why a re-read is required (null = the user took over). */
        @Volatile var rereadReason: String? = null,
    )
    private val tasks = HashMap<String, TaskInfo>()
    /** Adoption of a screen left by a previous process is tried once per process. */
    @Volatile private var adoptTried = false
    /** Set when this process adopted a screen left by a dead one (shown by status). */
    @Volatile var hostRestartNote: String? = null
    private const val K_HOST_PID = "host_pid"
    private fun rememberHostPid() { runCatching { prefs.edit().putInt(K_HOST_PID, android.os.Process.myPid()).apply() } }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    /** Elapsed-realtime when the idle screen will be released, 0 = not scheduled. */
    @Volatile var idleReleaseAt: Long = 0L
        private set
    private val idleRelease = Runnable {
        Thread {
            val owner = _state.value.ownerSessionId
            val busy = owner != null && synchronized(lock) { tasks.containsKey(owner) }
            if (!busy && holds == 0) releaseScreen("空闲 ${IDLE_TTL_MS / 60_000} 分钟，已释放画面（保留连接）", onlyIfIdle = true)
            idleReleaseAt = 0L
            // A background rule is watching this screen: keep it, look again later.
            if (holds > 0 && display != null) mainHandler.post { scheduleIdleRelease() }
        }.apply { isDaemon = true; name = "vscreen-idle-release" }.start()
    }

    private fun scheduleIdleRelease() {
        mainHandler.removeCallbacks(idleRelease)
        if (inspectorViewing()) { idleReleaseAt = 0L; return }
        idleReleaseAt = SystemClock.elapsedRealtime() + IDLE_TTL_MS
        mainHandler.postDelayed(idleRelease, IDLE_TTL_MS)
    }

    // ── v21: idle power saving ─────────────────────────────────────────────

    /** How long an idle screen keeps running before it is paused. */
    const val PARK_AFTER_MS = 30_000L

    private val idlePark = Runnable {
        Thread {
            val s = _state.value
            val owner = s.ownerSessionId
            val busy = owner != null && synchronized(lock) { tasks.containsKey(owner) }
            synchronized(lock) {
                val d = display
                if (!busy && (_state.value.ownerSessionId == null || !tasks.containsKey(_state.value.ownerSessionId)) && holds == 0 && _state.value.idle && _state.value.takeoverSessionId == null && d != null && !d.released &&
                    !inspectorViews.active(d.displayId, d.generation, _state.value.ownerSessionId) && VScreenStore.idlePowerSave.value) {
                    if (d.park()) {
                        _state.update { it.copy(powerSaving = true) }
                        AppLogger.info(TAG, "idle display ${d.displayId} paused to save power")
                    }
                }
            }
        }.apply { isDaemon = true; name = "vscreen-idle-park" }.start()
    }

    private fun scheduleIdlePark() {
        mainHandler.removeCallbacks(idlePark)
        if (!inspectorViewing() && VScreenStore.idlePowerSave.value) mainHandler.postDelayed(idlePark, PARK_AFTER_MS)
    }

    /** Wake a paused screen (display back on, frames flowing). Returns a note when it had been paused. */
    fun unpark(d: VScreenDisplay): String? {
        mainHandler.removeCallbacks(idlePark)
        if (!d.parked) return null
        val r = d.unpark()
        _state.update { if (display === d) it.copy(powerSaving = d.parked) else it }
        return r
    }

    /** The settings switch: turning it off wakes a paused screen at once. */
    fun setIdlePowerSave(on: Boolean) {
        VScreenStore.setIdlePowerSave(on)
        if (!on) display?.let { d -> Thread { runCatching { unpark(d) } }.apply { isDaemon = true }.start() }
        else if (_state.value.idle) scheduleIdlePark()
    }

    // ── background rules hold the idle screen ─────────────────────────────

    /** Background rules watching the screen between turns: while > 0 the idle screen is neither paused nor released. */
    @Volatile private var holds = 0
    /** Sessions with a chat turn running right now (onTaskStarted .. onTaskFinished). */
    private val turns = HashSet<String>()

    fun hold(on: Boolean) {
        val now = synchronized(lock) { holds = (holds + if (on) 1 else -1).coerceAtLeast(0); holds }
        if (on) {
            VScreenAwake.kick("盯守")
            mainHandler.removeCallbacks(idlePark)
            display?.takeIf { it.parked }?.let { d -> runCatching { unpark(d) } }
        } else if (now == 0 && _state.value.idle && display != null) {
            mainHandler.post { scheduleIdleRelease(); scheduleIdlePark() }
        }
    }

    fun holding(): Int = holds

    /** A background rule ran a command outside a chat turn: the screen goes back to idle (it is not a running task). */
    fun backgroundDone(sid: String) {
        if (synchronized(lock) { sid in turns }) return
        synchronized(lock) { tasks.remove(sid) }
        if (_state.value.ownerSessionId == sid && display != null) {
            _state.update { it.copy(operating = false, idle = true) }
            mainHandler.post { scheduleIdleRelease(); if (holds == 0) scheduleIdlePark() }
        }
    }

    private fun cancelIdleRelease() {
        if (idleReleaseAt == 0L) return
        mainHandler.removeCallbacks(idleRelease)
        idleReleaseAt = 0L
    }

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        VScreenDownscale.init(context)
        VScreenStore.init(context)
        VScreenMap.init(context)
        VScreenRules.init(context)
        VScreenAwake.init(context)
        runCatching {
            val home = context.packageManager.resolveActivity(
                android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME), 0,
            )?.activityInfo?.packageName
            VScreenShell.protectedPackages = setOfNotNull(context.packageName, "com.android.systemui", "android", home)
        }
        _state.update {
            it.copy(
                enabled = prefs.getBoolean(K_ENABLED, false),
                showPreview = prefs.getBoolean(K_PREVIEW, true),
                vision = prefs.getBoolean(K_VISION, true),
                accurateOcr = prefs.getBoolean(K_ACCURATE_OCR, true),
                recording = prefs.getBoolean(K_RECORDING, true),
            )
        }
        // Tracks of a previous process belong to screens that are gone.
        VScreenRecorder.clearAll()
        refreshStatus()
    }

    private fun ctx(): Context = appContext ?: error("BackgroundOperation.init was not called")

    fun appContextOrNull(): Context? = appContext

    // ── settings ───────────────────────────────────────────────────────────

    fun setEnabled(on: Boolean) {
        prefs.edit().putBoolean(K_ENABLED, on).apply()
        if (!on) {
            // Off = stop everything; using it again needs an explicit connect.
            stopAndRelease(reason = "已关闭后台操作")
            _state.update { it.copy(enabled = false) }
        } else {
            // Enabling is not connecting: a previous 停止并释放 / off still needs 连接.
            _state.update { it.copy(enabled = true, connectionError = null) }
        }
    }

    fun setAccurateOcr(on: Boolean) {
        prefs.edit().putBoolean(K_ACCURATE_OCR, on).apply()
        _state.update { it.copy(accurateOcr = on) }
    }

    fun setRecording(on: Boolean) {
        prefs.edit().putBoolean(K_RECORDING, on).apply()
        _state.update { it.copy(recording = on) }
    }

    fun setVision(on: Boolean) {
        prefs.edit().putBoolean(K_VISION, on).apply()
        _state.update { it.copy(vision = on) }
    }

    /** Per chat: where to read the model entry the chat is using right now (for 视觉模型). */
    private val entrySources = java.util.concurrent.ConcurrentHashMap<String, () -> String?>()

    fun setEntrySource(sessionId: String, source: () -> String?) {
        if (sessionId.isNotEmpty()) entrySources[sessionId] = source
    }

    fun sessionEntryId(sessionId: String?): String? =
        sessionId?.let { entrySources[it] }?.let { runCatching { it() }.getOrNull() }

    fun setShowPreview(on: Boolean) {
        prefs.edit().putBoolean(K_PREVIEW, on).apply()
        _state.update { it.copy(showPreview = on) }
    }

    /** Re-read Shizuku, accessibility and main-screen metrics. Cheap; call from UI. */
    fun refreshStatus() {
        val context = appContext ?: return
        ShizukuManager.refresh()
        val snap = ShizukuManager.snapshot.value
        val priv = when (snap.state) {
            ShizukuManager.State.READY -> Privilege.READY
            ShizukuManager.State.NEED_PERMISSION -> Privilege.NOT_AUTHORIZED
            ShizukuManager.State.NOT_RUNNING -> Privilege.NOT_RUNNING
            ShizukuManager.State.NOT_INSTALLED -> Privilege.NOT_INSTALLED
        }
        if (priv == Privilege.READY) VScreenPower.ensureOnce(context)
        val (mw, mh, dpi) = mainScreenMetrics(context)
        val live = display?.takeIf { !it.released }
        val w = live?.width ?: mw; val h = live?.height ?: mh
        _state.update {
            var next = it.copy(
                privilege = priv,
                accessibilityConnected = VScreenAccessibilityService.getInstance() != null,
                screenWidth = w, screenHeight = h, screenDpi = dpi,
            )
            // A READY connection whose privilege disappeared is no longer real.
            if (next.connection == Connection.READY && priv != Privilege.READY) {
                next = next.copy(
                    connection = Connection.ERROR,
                    connectionError = "特权连接已断开（Shizuku ${priv.label()}）",
                    needsExplicitReconnect = true,
                )
            }
            next
        }
        if (_state.value.connection == Connection.ERROR && display != null) releaseScreen("连接失效")
    }

    // ── connection ─────────────────────────────────────────────────────────

    /** Explicit 连接. Verifies the privileged channel for real; does not create a screen. */
    fun connect(): State {
        if (!_state.value.enabled) {
            _state.update { it.copy(connection = Connection.ERROR, connectionError = "请先启用后台操作") }
            return _state.value
        }
        _state.update { it.copy(connection = Connection.CONNECTING, connectionError = null) }
        refreshStatus()
        val s = _state.value
        val error: String? = when (s.privilege) {
            Privilege.NOT_INSTALLED -> "未安装 Shizuku：请用户安装并启动 Shizuku（或 Sui），再打开 ATVSX 授权"
            Privilege.NOT_RUNNING -> "Shizuku 服务未启动，请用无线调试启动后重试"
            Privilege.NOT_AUTHORIZED -> "ATVSX 尚未获得 Shizuku 授权"
            Privilege.READY -> {
                val r = VScreenShell.run(arrayOf("id"), 5_000L)
                if (r.exitCode != 0) "特权通道无响应：${r.combined.take(160)}"
                else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) "需要 Android 10 及以上（副屏输入定位）"
                else null
            }
        }
        _state.update {
            if (error == null) it.copy(connection = Connection.READY, connectionError = null, needsExplicitReconnect = false)
            else it.copy(connection = Connection.ERROR, connectionError = error, needsExplicitReconnect = true)
        }
        AppLogger.info(TAG, "connect -> ${_state.value.connection} ${error ?: ""}")
        return _state.value
    }

    /** 停止并释放: stop operating, destroy the screen; reuse needs an explicit connect. */
    fun stopAndRelease(reason: String = "已停止并释放") {
        releaseScreen(reason)
        synchronized(lock) { tasks.clear() }
        _state.update {
            it.copy(
                connection = Connection.DISCONNECTED,
                connectionError = null,
                needsExplicitReconnect = true,
                takeoverSessionId = null,
                operating = false,
                note = reason,
            )
        }
    }

    /** Apps whose resolution downscaling we turned off for the background screen; restored on release. */
    private val unscaled = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** Turn off vendor/game downscaling for [pkg] until the screen is released. */
    /** [changed] = a setting really changed, so a cold start can help; otherwise do not restart. */
    data class DownscaleFix(val changed: Boolean, val status: String, val text: String)

    fun disableDownscale(pkg: String): DownscaleFix {
        val aps = runCatching { VScreenDownscale.apsDisable(pkg) }
            .getOrElse { VScreenDownscale.Outcome(VScreenDownscale.Status.FAILED, "荣耀APS：${it.message}") }
        return when (aps.status) {
            VScreenDownscale.Status.CHANGED -> { unscaled.add(pkg); DownscaleFix(true, "aps_changed", aps.text) }
            // No vendor APS on this phone (vivo, Xiaomi, ...): Android's own per-app switches are the lever.
            VScreenDownscale.Status.UNSUPPORTED -> { unscaled.add(pkg); DownscaleFix(true, "android_switches", VScreenShell.disableDownscale(pkg)) }
            VScreenDownscale.Status.DENIED -> DownscaleFix(false, "permission_denied", aps.text)
            VScreenDownscale.Status.ALREADY_FULL -> DownscaleFix(false, "not_from_aps", aps.text)
            VScreenDownscale.Status.FAILED -> DownscaleFix(false, "failed", aps.text)
        }
    }

    /** Was downscaling already turned off for [pkg] on this screen? */
    fun isUnscaled(pkg: String): Boolean = unscaled.contains(pkg)

    fun currentDisplayId(): Int? = display?.takeIf { !it.released }?.displayId

    /** v0.5: the live background screen (null when none). */
    fun currentDisplay(): VScreenDisplay? = display?.takeIf { !it.released }

    // A local human inspector is not an AI task. It must never resume a stopped AI or steal its session.
    private val inspectorViews = InspectorViewRegistry()
    // Serialize finite local capture/prepare with explicit display teardown; never a permanent release veto.
    private val inspectorUseLock = Any()
    internal fun <T> withInspectorDisplay(ticket: InspectorViewTicket, block: (VScreenDisplay) -> T): T = synchronized(inspectorUseLock) {
        val d = synchronized(lock) {
            if (!isInspectorViewValid(ticket)) throw ActionError("STALE_SCREEN", "副屏已变化，请重新打开布局")
            display ?: throw ActionError("NO_DISPLAY", "副屏已关闭")
        }
        block(d)
    }
    private fun inspectorViewing(): Boolean = synchronized(lock) {
        val d = display
        inspectorViews.active(d?.takeIf { !it.released }?.displayId, d?.generation, _state.value.ownerSessionId)
    }
    internal fun beginInspectorView(): InspectorViewTicket = synchronized(lock) {
        val d = display?.takeIf { !it.released && it.displayId > 0 }
            ?: throw ActionError("NO_DISPLAY", "副屏已关闭，请先打开副屏")
        inspectorViews.active(d.displayId, d.generation, _state.value.ownerSessionId)
        val ticket = inspectorViews.begin(java.util.UUID.randomUUID().toString(), d.displayId, d.generation, _state.value.ownerSessionId)
        cancelIdleRelease()
        mainHandler.removeCallbacks(idlePark)
        ticket
    }
    internal fun isInspectorViewValid(ticket: InspectorViewTicket): Boolean = synchronized(lock) {
        val d = display?.takeIf { !it.released }
        inspectorViews.valid(ticket, d?.displayId, d?.generation, _state.value.ownerSessionId)
    }
    internal fun endInspectorView(ticket: InspectorViewTicket) {
        synchronized(lock) {
            val d = display
            val applies = inspectorViews.valid(ticket, d?.displayId, d?.generation, _state.value.ownerSessionId)
            if (!inspectorViews.end(ticket) || !applies || d == null) return
            if (!inspectorViews.active(d.displayId, d.generation, _state.value.ownerSessionId) && _state.value.idle && !d.released) {
                mainHandler.post { scheduleIdleRelease(); scheduleIdlePark() }
            }
        }
    }
    /** Called off the UI thread, only because a human explicitly opened the inspector. */
    internal fun prepareInspectorView(ticket: InspectorViewTicket) = withInspectorDisplay(ticket) { d ->
        val pkg = VScreenShell.topPackage(d.displayId) ?: throw ActionError("NO_APP", "副屏当前没有应用")
        if (VScreenStore.ruleFor(pkg) == VScreenStore.Rule.BLOCK) throw ActionError("APP_BLOCKED", "该应用禁止读取，不能查看布局")
        if (!isInspectorViewValid(ticket)) throw ActionError("STALE_SCREEN", "检查已关闭")
        if (d.parked) unpark(d)
        if (!isInspectorViewValid(ticket)) throw ActionError("STALE_SCREEN", "检查已关闭")
        VScreenAwake.ensure(d)
        VScreenAwake.kick("用户查看布局")
        d.awaitFrameAfterInfo(SystemClock.elapsedRealtime(), 300)
        Unit
    }

    // Local manual creation has its own lifetime, not a synthetic AI task.
    private const val MANUAL_DISPLAY_OWNER = "atvsx-local-human"
    private var manualView: InspectorViewTicket? = null
    internal fun manuallyOpened(): Boolean = synchronized(lock) {
        val ticket = manualView ?: return@synchronized false
        _state.value.ownerSessionId == MANUAL_DISPLAY_OWNER && isInspectorViewValid(ticket)
    }
    private fun requireDisplayConnection(explicitLocal: Boolean) {
        val state = _state.value
        if (!state.enabled) throw ActionError("DISABLED", "请先在首页启动 ATVSX 服务")
        if (state.connection == Connection.READY) return
        if (!explicitLocal && state.needsExplicitReconnect && state.connection == Connection.DISCONNECTED)
            throw ActionError("NOT_CONNECTED", "连接已停止，请在 ATVSX 本机重新连接")
        val after = connect()
        if (after.connection != Connection.READY)
            throw ActionError("NOT_CONNECTED", after.connectionError ?: "副屏连接未就绪")
    }

    /** Explicit native button only; not exposed through the MCP command table. */
    internal fun openManualDisplay(): Int = synchronized(inspectorUseLock) {
        manualStage(com.kilon.agentvscreen.host.DevilLog.Event.MANUAL_CONNECT) { requireDisplayConnection(explicitLocal = true) }
        manualStage(com.kilon.agentvscreen.host.DevilLog.Event.MANUAL_OPEN) { openConnectedManualDisplay() }
    }
    private inline fun <T> manualStage(event: com.kilon.agentvscreen.host.DevilLog.Event, block: () -> T): T = try {
        block().also { com.kilon.agentvscreen.host.DevilLog.record(event, 1L) }
    } catch (e: Exception) {
        com.kilon.agentvscreen.host.DevilLog.record(event, 0L)
        throw e
    }
    private fun openConnectedManualDisplay(emptyGeneration: Long? = null): Int {
        return synchronized(lock) manualOpen@ {
            if (emptyGeneration != null && !ManualDisplayPolicy.matchesPicker(null, emptyGeneration, _state.value.displayId, _state.value.generation))
                throw ActionError("STALE_SCREEN", "已出现其他副屏，请重新选择应用")
            when (ManualDisplayPolicy.open(_state.value.enabled, _state.value.connection == Connection.READY, display?.released == false)) {
                ManualDisplayPolicy.Decision.SERVICE_OFF -> throw ActionError("DISABLED", "请先在首页启动 ATVSX 服务")
                ManualDisplayPolicy.Decision.NOT_CONNECTED -> throw ActionError("NOT_CONNECTED", "请先连接 Shizuku；无需连接 AI 或 MCP")
                ManualDisplayPolicy.Decision.REUSE -> {
                    val current = display!!
                    val owner = _state.value.ownerSessionId
                    val ticket = beginInspectorView()
                    try {
                        if (VScreenShell.topPackage(current.displayId) != null) prepareInspectorView(ticket)
                        else {
                            if (current.parked) unpark(current)
                            VScreenAwake.ensure(current)
                        }
                    } finally { endInspectorView(ticket) }
                    if (!ManualDisplayPolicy.showExisting(display === current && !current.released, _state.value.ownerSessionId != owner))
                        throw ActionError("STALE_SCREEN", "副屏已变化，请重试")
                    _state.update { it.copy(windowHidden = false, showPreview = true) }
                    return@manualOpen current.displayId
                }
                ManualDisplayPolicy.Decision.CREATE -> Unit
            }
            val (w, h, dpi) = screenSizeFor(ctx())
            val d = VScreenDisplay.create(ctx(), "atvsx-manual-display", w, h, dpi).getOrElse {
                throw ActionError("CREATE_FAILED", it.message ?: "创建副屏失败，请检查 Shizuku 连接")
            }
            // Never use an untrusted fallback for local application launching.
            if (!d.shellOwned || !d.trusted || d.displayId <= 0) {
                d.release()
                throw ActionError("UNTRUSTED_DISPLAY", "未能创建受信任副屏；不会改为打开主屏")
            }
            display = d
            setupGeometry(d)
            rememberHostPid()
            _state.update { it.copy(displayId = d.displayId, generation = d.generation, ownerSessionId = MANUAL_DISPLAY_OWNER,
                idle = true, windowHidden = false, showPreview = true, powerSaving = false, note = "手动副屏已打开，请选择应用；AI 停止状态不变") }
            manualView = beginInspectorView()
            runCatching { VScreenShell.hideImeOn(ctx(), d.displayId) }
            VScreenAwake.kick("用户手动打开副屏")
            d.displayId
        }
    }
    private fun manualTicketForManagement(): InspectorViewTicket = synchronized(lock) {
        val ticket = manualView ?: throw ActionError("NOT_MANUAL_DISPLAY", "当前副屏不属于手动入口，只能查看，不能改动原会话")
        val owner = _state.value.ownerSessionId
        if (!ManualDisplayPolicy.mayManage(owner == MANUAL_DISPLAY_OWNER, isInspectorViewValid(ticket),
                owner != null && tasks.containsKey(owner), _state.value.takeoverSessionId != null))
            throw ActionError("BUSY", "副屏正在使用或已变化，不能在这里切换应用或关闭")
        ticket
    }
    /** A picker is bound to the screen it was opened for, or to the absence of a screen. */
    internal fun launchManualApp(packageName: String, expectedDisplay: Int?, expectedGeneration: Long): String =
        synchronized(inspectorUseLock) {
            manualStage(com.kilon.agentvscreen.host.DevilLog.Event.MANUAL_APP) {
                launchPickedApp(packageName, expectedDisplay, expectedGeneration)
            }
        }
    private fun launchPickedApp(packageName: String, expectedDisplay: Int?, expectedGeneration: Long): String {
        val clean = packageName.trim()
        if (!Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+").matches(clean)) throw ActionError("INVALID_ARGS", "应用包名不合法")
        if (clean == ctx().packageName || clean == "android" || clean == "com.android.systemui")
            throw ActionError("INVALID_APP", "该包不是允许在此打开的普通应用入口")
        if (ctx().packageManager.getLaunchIntentForPackage(clean) == null)
            throw ActionError("APP_NOT_FOUND", "没有找到该应用的桌面启动入口")
        if (VScreenStore.ruleFor(clean) == VScreenStore.Rule.BLOCK) throw ActionError("APP_BLOCKED", "该应用被你禁止在副屏读取或操作")
        val initial = _state.value
        if (!ManualDisplayPolicy.matchesPicker(expectedDisplay, expectedGeneration, initial.displayId, initial.generation))
            throw ActionError("STALE_SCREEN", "副屏已变化，请重新选择应用")
        if (expectedDisplay == null) {
            manualStage(com.kilon.agentvscreen.host.DevilLog.Event.MANUAL_CONNECT) { requireDisplayConnection(explicitLocal = true) }
            manualStage(com.kilon.agentvscreen.host.DevilLog.Event.MANUAL_OPEN) { openConnectedManualDisplay(expectedGeneration) }
        }
        val current = _state.value
        val d = currentDisplay() ?: throw ActionError("NO_DISPLAY", "副屏已关闭")
        fun maySwitch(): Boolean {
            val st = _state.value
            return currentDisplay() === d && ManualDisplayPolicy.matchesPicker(d.displayId, d.generation, st.displayId, st.generation) &&
                ManualDisplayPolicy.maySwitch(manuallyOpened(), st.ownerSessionId, st.takeoverSessionId)
        }
        if (!maySwitch()) throw ActionError("USER_TAKEOVER_REQUIRED", "请先接管当前副屏，再切换应用")
        if (!d.shellOwned || !d.trusted || d.displayId <= 0)
            throw ActionError("INVALID_DISPLAY", "只能在受信任副屏打开应用")
        GroupEvidence.requireIsolated(d)
        val ticket = beginInspectorView()
        try {
            if (d.parked) unpark(d)
            VScreenAwake.ensure(d)
            if (!maySwitch() || !isInspectorViewValid(ticket)) throw ActionError("STALE_SCREEN", "副屏或接管状态已变化")
            com.kilon.agentvscreen.cmd.InspectorProposals.invalidateDisplay(d.displayId, d.generation)
            val result = VScreenShell.launch(d.displayId, clean, null, VScreenShell.LaunchMode.KEEP)
            if (!result.ok) throw ActionError(result.code, result.message)
            val message = if (VScreenShell.topPackage(d.displayId) == clean) "已在副屏打开应用"
                else "启动请求已发送，尚未确认应用在副屏显示，请查看副屏"
            _state.update { if (it.displayId == current.displayId && it.generation == current.generation) it.copy(note = message) else it }
            return message
        } finally { endInspectorView(ticket) }
    }
    internal fun closeManualDisplay() = synchronized(inspectorUseLock) {
        manualTicketForManagement()
        releaseScreen("用户关闭了手动副屏")
    }
    /** Keep its page but let a subsequent explicit agent request acquire the idle screen. Stop remains stopped. */
    internal fun handBackFromUi(expected: State) {
        synchronized(lock) {
            val s = _state.value
            if (s.displayId == null || s.displayId != expected.displayId || s.generation != expected.generation ||
                s.ownerSessionId != expected.ownerSessionId || s.userStopped != expected.userStopped ||
                s.takeoverSessionId != expected.takeoverSessionId) return
            if (!manuallyOpened() || s.userStopped) { userResume(); return }
            if (holds > 0 || tasks.containsKey(MANUAL_DISPLAY_OWNER)) return
            val ticket = manualView ?: return
            if (!isInspectorViewValid(ticket)) return
            _state.update { it.copy(takeoverSessionId = null) }
            retireManual(ticket)
        }
    }

    private fun retireManual(ticket: InspectorViewTicket) {
        manualView = null
        endInspectorView(ticket)
        _state.update { it.copy(idle = true, agentTitle = null, note = "已让出 · 等待下一位 AI 执行 claim") }
        syncRelay()
        scheduleIdleRelease(); scheduleIdlePark()
    }

    internal fun yieldManualDisplay(expected: State) = synchronized(inspectorUseLock) {
        synchronized(lock) {
            val ticket = manualTicketForManagement()
            if (ticket.displayId != expected.displayId || ticket.generation != expected.generation)
                throw ActionError("STALE_SCREEN", "副屏已变化，请刷新后再交接")
            retireManual(ticket)
        }
    }

    /** v0.5: work is pending on the background screen — the owner's chat turn is running, or a watch holds it. */
    fun needsAwake(): Boolean {
        val d = display ?: return false
        if (d.released) return false
        val owner = _state.value.ownerSessionId
        return holds > 0 || inspectorViewing() || synchronized(lock) { owner != null && owner in turns }
    }

    private fun restoreDownscale() {
        val pk = synchronized(unscaled) { unscaled.toList().also { unscaled.clear() } }
        val leftovers = VScreenDownscale.pending()
        if (pk.isNotEmpty() || leftovers.isNotEmpty()) Thread {
            pk.forEach { VScreenShell.resetDownscale(it) }
            VScreenDownscale.restoreAll()
        }.apply { isDaemon = true }.start()
    }

    /** `screen downscale restore`: put every saved setting back now (screen stays). */
    fun restoreDownscaleNow(): List<String> {
        val pk = synchronized(unscaled) { unscaled.toList().also { unscaled.clear() } }
        pk.forEach { VScreenShell.resetDownscale(it) }
        return pk.map { "已重置 $it 的 Android 降分辨率开关" } + VScreenDownscale.restoreAll()
    }

    private val releaseListeners = java.util.concurrent.CopyOnWriteArrayList<(Int) -> Unit>()

    /** Called with the display id after a screen is released, so per-display caches can be dropped. */
    fun onScreenReleased(listener: (Int) -> Unit) { releaseListeners += listener }

    private fun releaseScreen(reason: String, onlyIfIdle: Boolean = false) = synchronized(inspectorUseLock) {
        releaseScreenInner(reason, onlyIfIdle)
    }
    private fun releaseScreenInner(reason: String, onlyIfIdle: Boolean) {
        val d = synchronized(lock) {
            val cur = display ?: return
            val owner = _state.value.ownerSessionId
            if (onlyIfIdle && relay.reserved()!=null && relay.remaining()>0) { mainHandler.post { scheduleIdleRelease() }; return }
            if (onlyIfIdle && _state.value.takeoverSessionId != null) { mainHandler.post { scheduleIdleRelease() };return }
            if (onlyIfIdle && (!_state.value.idle || holds > 0 || (owner != null && tasks.containsKey(owner)) || inspectorViews.active(cur.displayId, cur.generation, owner))) return
            inspectorViews.clear()
            manualView = null
            checked = null
            workLease = null
            display = null
            cur
        }
        cancelIdleRelease()
        mainHandler.removeCallbacks(idlePark)
        _state.update { it.copy(powerSaving = false) }
        // Close whatever app was left on the screen so it does not hop to the
        // main display when its display disappears.
        runCatching { VScreenShell.finger(d.displayId, "cancel", 0, -1, -1) }
        runCatching { VScreenShell.closeAllOnDisplay(d.displayId) }
            .onSuccess { AppLogger.info(TAG, "release close: ${it.message}") }
        d.release()
        releaseListeners.forEach { l -> runCatching { l(d.displayId) }.onFailure { AppLogger.warning(TAG, "release listener: ${it.message}") } }
        restoreDownscale()
        // The page the flags were about is gone with the screen: the next screen starts with nothing to re-read.
        synchronized(lock) { tasks.values.forEach { it.rereadRequired = false; it.rereadReason = null } }
        _state.update { it.copy(displayId = null, ownerSessionId = null, takeoverSessionId = null, operating = false, note = reason) }
        AppLogger.info(TAG, "released display ${d.displayId} gen=${d.generation}: $reason")
    }

    // ── task lifecycle (driven by ChatViewModel's isStreaming edge) ────────

    fun onTaskStarted(sessionId: String) {
        synchronized(lock) {
        if (sessionId.isEmpty()) return
        if (_state.value.ownerSessionId == sessionId) {
            cancelIdleRelease(); mainHandler.removeCallbacks(idlePark); _state.update { it.copy(idle = false) }
            display?.takeIf { it.parked }?.let { d -> Thread { runCatching { unpark(d) } }.apply { isDaemon = true }.start() }
        }
        synchronized(lock) {
            tasks[sessionId] = TaskInfo(sessionId)
            turns.add(sessionId)
        }
        }
        // A window the user hid during the previous turn comes back for the new one.
        if (_state.value.windowHidden) _state.update { it.copy(windowHidden = false) }
        VScreenAwake.kick("任务开始")
    }

    /**
     * Normal end, stop, or error of a chat turn: keep the screen (and the
     * page it is on) for [IDLE_TTL_MS], then release it. The connection is kept.
     */
    fun onTaskFinished(sessionId: String) {
        if (sessionId.isEmpty()) return
        synchronized(lock) {
        if (com.kilon.agentvscreen.api.Turns.sessions().contains(sessionId)) return
        if (workLease?.t?.pin?.sid == sessionId) workLease = null
        tasks.remove(sessionId); turns.remove(sessionId)
        // A finger the agent left down (run … --keep without a release) never outlives the turn.
        if (_state.value.ownerSessionId == sessionId) display?.let { d ->
            Thread { runCatching { VScreenShell.finger(d.displayId, "cancel", 0, -1, -1) } }.apply { isDaemon = true }.start()
        }
        if (_state.value.ownerSessionId == sessionId && display != null) {
            // An agent deadline must not release a human takeover.
            _state.update { it.copy(operating = false, idle = true, agentTitle = null, note = "本轮结束，副屏保留 ${IDLE_TTL_MS / 60_000} 分钟") }
            syncRelay()
            scheduleIdleRelease()
            scheduleIdlePark()
        }
    }

    }

    /** `vscreen release`: destroy the screen now (connection kept). */
    internal fun releaseDegraded(sid: String, target: VScreenDisplay): Boolean = synchronized(inspectorUseLock) {
        synchronized(lock) {
            val s = _state.value
            if (target.shellOwned || target !== display || s.ownerSessionId != sid || s.userStopped ||
                s.takeoverSessionId != null || s.operating || holds > 0 || inspectorViewing()) false
            else { releaseScreenInner("释放受限副屏", false); display == null && target.released }
        }
    }
    fun releaseNow(sessionId: String) {
        if (_state.value.ownerSessionId == sessionId) releaseScreen("已按要求释放画面（保留连接）")
    }

    // ── takeover (接管) ────────────────────────────────────────────────────

    fun beginTakeover(sessionId: String): Boolean {
        val s = _state.value
        if (s.displayId == null || s.ownerSessionId != sessionId) return false
        mainHandler.removeCallbacks(idlePark)
        display?.takeIf { it.parked }?.let { d -> Thread { runCatching { unpark(d) } }.apply { isDaemon = true }.start() }
        workLease = null
        checked = null
        _state.update { it.copy(takeoverSessionId = sessionId) }
        return true
    }

    /** 1.1: the user's Stop: refuse the agent (USER_STOPPED) until [userResume]; a finger the agent holds is lifted. */
    fun userStop() {
        workLease = null
        localPermit.set(null)
        checked = null
        val d = display
        _state.update { it.copy(userStopped = true, stoppedAt = System.currentTimeMillis(), takeoverSessionId = null, operating = false) }
        d?.let { Thread { runCatching { VScreenShell.finger(it.displayId, "cancel", 0, -1, -1) } }.apply { isDaemon = true }.start() }
        AppLogger.info(TAG, "user stop")
    }

    /** 1.1: hand back to the agent after Stop or takeover; its next action is told to look first. */
    fun userResume() {
        val s = _state.value
        synchronized(lock) { s.ownerSessionId?.let { tasks[it]?.rereadRequired = true } }
        _state.update { it.copy(userStopped = false, stoppedAt = 0L, takeoverSessionId = null) }
        AppLogger.info(TAG, "user allowed the AI to continue")
    }

    /**
     * 1.1.6: the window's ×, always one tap. It only answers "I don't want to look at this now":
     *  - while a turn runs (AI acting / waiting / you holding the screen): the window goes away for the rest of this turn,
     *    the AI keeps working in the background (a takeover is handed back: a hidden screen cannot be driven);
     *  - when nothing runs (idle, or you stopped the AI): the screen itself is closed; the agent's next launch builds a
     *    new one. A Stop lock is NOT lifted by this: it stays, and the notification keeps saying so.
     * Returns what happened, for a short toast.
     */
    fun closeWindow(): String {
        val s = _state.value
        val owner = s.ownerSessionId ?: return "没有副屏"
        val turnRunning = synchronized(lock) { owner in turns }
        if (s.userStopped || !turnRunning) {
            releaseScreen(if (s.userStopped) "你从悬浮窗关闭了副屏（AI 仍处于停止状态）" else "你从悬浮窗关闭了副屏")
            _state.update { it.copy(windowHidden = false) }
            return if (s.userStopped) "副屏已关闭。AI 仍是停止状态：要让它继续，在通知里点“允许继续”" else "副屏已关闭"
        }
        if (s.takeoverSessionId != null) {
            synchronized(lock) { tasks[owner]?.rereadRequired = true }
            _state.update { it.copy(takeoverSessionId = null) }
        }
        _state.update { it.copy(windowHidden = true) }
        AppLogger.info(TAG, "window hidden by the user (AI keeps working)")
        return "小窗已收起，AI 继续在后台工作。通知栏的“显示小窗”可以再打开"
    }

    /** 1.1.6: bring the hidden window back (notification action, app home). */
    fun showWindow() { _state.update { it.copy(windowHidden = false) } }

    /**
     * 1.1.6: one text for every USER_STOPPED refusal, so the agent can tell the user exactly when it happened and how to
     * undo it (the user may not have seen the app since). The agent itself can never lift it.
     */
    fun userStoppedMessage(): String {
        val at = _state.value.stoppedAt
        val whenText = if (at > 0) java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(at)) + " " else ""
        return "用户在 ${whenText}按了悬浮窗上的“停止 AI”，所以你的操作现在都会被拒绝（动作没有执行）。这是用户的安全开关，你解除不了，不要重试。" +
            "请原样转告用户：要让我继续，下拉通知栏，在“已停止 AI”那条通知上点“允许继续”；也可以点悬浮窗上的“交还 AI”，或打开 ATVSX 首页点“允许继续”。"
    }

    fun setTitle(sessionId: String, title: String?) {
        if (_state.value.ownerSessionId != null && _state.value.ownerSessionId != sessionId) return
        _state.update { it.copy(agentTitle = title?.trim()?.take(40)?.takeIf { t -> t.isNotEmpty() }) }
    }

    fun endTakeover(sessionId: String) {
        if (_state.value.takeoverSessionId != sessionId) return
        synchronized(lock) { tasks[sessionId]?.rereadRequired = true }
        _state.update { it.copy(takeoverSessionId = null) }
    }

    /** User touch while holding the screen. Maps preview coordinates already converted to screen px. */
    fun userTap(sessionId: String, x: Int, y: Int) = userInput(sessionId) { VScreenShell.tap(it, x, y) }

    fun userSwipe(sessionId: String, x1: Int, y1: Int, x2: Int, y2: Int, ms: Int) =
        userInput(sessionId) { VScreenShell.swipe(it, x1, y1, x2, y2, ms) }

    fun userBack(sessionId: String) = userInput(sessionId) { VScreenShell.key(it, "back") }

    private fun userInput(sessionId: String, op: (Int) -> VScreenShell.Outcome) {
        val s = _state.value
        val id = s.displayId ?: return
        if (s.takeoverSessionId != sessionId) return
        Thread { runCatching { if (GroupEvidence.permits(id) && _state.value.takeoverSessionId == sessionId) op(id) } }.apply { isDaemon = true; name = "vscreen-user-input" }.start()
    }

    // ── agent side ─────────────────────────────────────────────────────────

    class ActionError(val code: String, message: String) : Exception(message)

    /** Current screen if [sessionId] may act on it; creates one when allowed. */
    @Throws(ActionError::class)
    fun acquire(sessionId: String?, create: Boolean, landscape: Boolean? = null, scale: Double = 1.0): VScreenDisplay {
        val d = acquireInner(sessionId, create, landscape, scale)
        mainHandler.removeCallbacks(idlePark)
        if (d.parked) unpark(d)?.let { _state.update { st -> st.copy(note = it) } }
        if (d.parked) throw ActionError("DISPLAY_NOT_AWAKE", "画面仍暂停；未执行操作，使用 act 重试")
        return d
    }

    /** Strict read path: only the already-owned live display. It never connects, adopts, unparks, or changes geometry. */
    @Throws(ActionError::class)
    fun acquireExistingOwned(sessionId: String?): VScreenDisplay {
        val sid = sessionId?.takeIf { it.isNotEmpty() }
            ?: throw ActionError("NO_SESSION", "没有会话（请求头 X-VScreen-Session）")
        val s = _state.value
        val d = display
        if (!s.enabled || s.connection != Connection.READY || s.ownerSessionId != sid || d == null || d.released || d.parked)
            throw ActionError("NO_OWNED_SCREEN", "严格只读拒绝：没有当前会话已持有的活动副屏；不会连接、接管、唤醒或读取主屏。若用户或原会话已让出，请先使用 claim 查看原页面")
        return d
    }

    private data class Checked(val sid: String, val screen: VScreenDisplay, val rotation: Int, val remote: android.os.IBinder)
    internal fun litEnvironment() = org.json.JSONObject().apply {
        val unlocked = runCatching { ctx().getSystemService(android.app.KeyguardManager::class.java)?.let { !it.isDeviceLocked && !it.isKeyguardLocked } }.getOrNull()
        val primaryOn = runCatching { ctx().getSystemService(android.hardware.display.DisplayManager::class.java)?.getDisplay(0)?.let { it.state == android.view.Display.STATE_ON } }.getOrNull()
        put("device_unlocked", unlocked ?: org.json.JSONObject.NULL)
        put("primary_on", primaryOn ?: org.json.JSONObject.NULL)
        put("developer_log_enabled", com.kilon.agentvscreen.host.DevilLog.isEnabled())
        put("help", "help lit")
        put("observation_only",true)
    }
    internal fun connectionInfo(sid: String): org.json.JSONObject {
        val s = _state.value
        val privileged = ShizukuManager.isReady()
        return org.json.JSONObject().put("connection",s.connection.name).put("enabled",s.enabled)
            .put("privilege",ShizukuManager.snapshot.value.state.name).put("service_connected",VScreenRemoteDisplay.isConnected())
            .put("needs_explicit_reconnect",s.needsExplicitReconnect).put("has_display",s.displayId != null)
            .put("owned_by_this_session",s.displayId != null && s.ownerSessionId == sid)
            .put("accessibility_connected",VScreenAccessibilityService.getInstance()!=null)
            .put("runtime_verified",false).put("snapshot_only",true).put("lit_environment",litEnvironment())
            .put("user_stopped",s.userStopped).put("user_takeover",s.takeoverSessionId != null)
            .put("connection_error_present",s.connectionError != null)
            .put("last_remote_error_stage",DisplayGuard.errorStage(VScreenDisplay.lastRemoteError))
            .put("display_id",if (s.ownerSessionId == sid) s.displayId ?: org.json.JSONObject.NULL else org.json.JSONObject.NULL)
            .put("generation",if (s.ownerSessionId == sid && s.displayId != null) s.generation else org.json.JSONObject.NULL)
            .put("next",DisplayGuard.next(s.enabled,s.userStopped || s.takeoverSessionId != null,privileged,s.connection.name,s.displayId != null,s.needsExplicitReconnect))
    }
    private val probing = java.util.concurrent.Semaphore(1)
    internal fun connectOnly(sid: String): org.json.JSONObject {
        if (!probing.tryAcquire()) throw ActionError("CONNECT_BUSY", "连接检查中")
        try {
            fun idle(): State = synchronized(lock) {
                val s = _state.value
                if (!s.enabled || s.needsExplicitReconnect || s.userStopped || s.takeoverSessionId != null)
                    throw ActionError("LOCAL_CONFIRMATION_REQUIRED", "请由用户核对连接状态")
                if (s.connection == Connection.CONNECTING || s.displayId != null || display != null || s.operating ||
                    holds > 0 || relay.count() > 0 || relay.reserved() != null || tasks.isNotEmpty() || turns.isNotEmpty())
                    throw ActionError("CONNECT_BUSY", "只在空闲且无副屏时检查")
                if (!ShizukuManager.isReady()) throw ActionError("PRIVILEGE_NOT_READY", "未取得可用特权通道")
                s
            }
            val before = idle()
            val pass = runCatching {
                val result = VScreenShell.run(arrayOf("id", "-u"), 5000L)
                result.exitCode == 0 && DisplayGuard.privilegedUid(result.stdout)
            }.getOrDefault(false)
            synchronized(lock) {
                val after = idle()
                if (before !== after || !_state.compareAndSet(after, after.copy(
                        privilege = Privilege.READY, connection = if (pass) Connection.READY else Connection.ERROR,
                        connectionError = if (pass) null else "SHELL_PROBE_FAILED")))
                    throw ActionError("STATE_CHANGED", "状态变化，请重新查询")
            }
            if (!pass) throw ActionError("SHELL_PROBE_FAILED", "特权通道检查未通过")
            return connectionInfo(sid).put("snapshot_only",false).put("shell_probe_pass",true).put("created",false).put("app_launched",false)
        } finally { probing.release() }
    }
    // Read-only, local PM lookup. No labels, shell resolution, persistent inventory or logging.
    private fun litCandidate(sid: String, d: VScreenDisplay, pin: Checked?, reason: String): LitAdvice.Proposal {
        if (pin == null || pin.screen !== d || checked !== pin || pin.sid != sid ||
            !DisplayGuard.sessionValid("display-diagnostics", sid)) return LitAdvice.Proposal("STALE_SCREEN")
        if (reason != "CHECK_AT_DISPATCH") return LitAdvice.Proposal(reason)
        return try {
            val pm = ctx().packageManager
            val entries = LauncherInventory.entries(pm).mapNotNull { it.activityInfo }
            val proposal = LitAdvice.propose(reason, DisplayGuard.capable(d), d.displayId, d.generation, {
                LitAdvice.installedMatches(entries.asSequence().map { it.packageName }.distinct())
            }) { pkg ->
                val matching = entries.filter { it.packageName == pkg }
                val info = matching.firstOrNull()?.applicationInfo
                when {
                    info == null || info.packageName != pkg || !LitPolicy.matches(pkg) ||
                        (info.flags and android.content.pm.ApplicationInfo.FLAG_INSTALLED) == 0 -> "TARGET_UNKNOWN"
                    !info.enabled || (info.flags and android.content.pm.ApplicationInfo.FLAG_SUSPENDED) != 0 -> "TARGET_DISABLED"
                    pkg == ctx().packageName || VScreenShell.isProtected(pkg) ||
                        VScreenStore.ruleFor(pkg) in setOf(VScreenStore.Rule.BLOCK, VScreenStore.Rule.READONLY) -> "APP_BLOCKED"
                    matching.none { it.enabled && it.exported && it.permission.isNullOrEmpty() } -> "NO_LAUNCHER"
                    else -> litRouteProblem(pin, pkg)
                }
            }
            if (proposal.command == null) return proposal
            val s = _state.value
            if (checked !== pin || s.operating || s.userStopped || s.takeoverSessionId != null ||
                sid == MANUAL_DISPLAY_OWNER || manuallyOpened() || inspectorViewing() || holds > 0 ||
                relay.reserved() != null || relay.count() > 0 || s.privilege != Privilege.READY ||
                s.needsExplicitReconnect || litAttempt == d.generation) return LitAdvice.Proposal("STATE_CHANGED")
            val g = GroupEvidence.inspect(d)
            val env = litEnvironment()
            val now = LitPolicy.reason(true, false, g.group, g.main, env.optBoolean("primary_on"),
                VScreenAwake.stateOf(d) == android.view.Display.STATE_ON, env.optBoolean("device_unlocked"),
                env.optBoolean("developer_log_enabled"), VScreenAccessibilityService.getInstance() != null)
            if (now == reason) proposal else LitAdvice.Proposal(now)
        } catch (_: Exception) { LitAdvice.Proposal("CANDIDATE_CHECK_UNKNOWN") }
    }

    private fun litRouteProblem(pin: Checked, pkg: String): String? {
        val main = VScreenRemoteDisplay.listTasksIfConnected(0) ?: return "MAIN_UNKNOWN"
        if (main.any { it.pkg.isNullOrBlank() }) return "MAIN_UNKNOWN"
        if (main.any { it.pkg == pkg || it.component?.substringBefore('/') == pkg }) return "TARGET_ON_MAIN"
        val facts = VScreenRemoteDisplay.routeSnapshot(pin.remote, pin.screen.displayId) ?: return "ROUTE_UNKNOWN"
        facts.problem(needTarget = false)?.let { return it }
        if (facts.side.isNotEmpty()) return "DISPLAY_NOT_EMPTY"
        if (main.map { it.taskId }.toSet() != facts.main) return "ROUTE_CHANGED"
        if (VScreenRemoteDisplay.focusDisplayIfConnected() != 0) return "FOCUS_UNKNOWN"
        return null
    }

    internal fun checkOnly(sid: String, diagnostics: Boolean = false): org.json.JSONObject {
        val original = checked
        val s = _state.value
        if (s.displayId == null) throw ActionError("NO_DISPLAY", "没有副屏，未创建")
        if (s.ownerSessionId != sid || s.userStopped || s.takeoverSessionId != null || s.operating)
            throw ActionError("PREFLIGHT_BUSY", "没有可复核的本会话副屏")
        val d = checkedScreen(sid, diagnostic = true)
        val empty = VScreenRemoteDisplay.listTasksIfConnected(d.displayId)?.isEmpty()
            ?: throw ActionError("TASKS_UNAVAILABLE", "无法核对任务")
        if (checkedScreen(sid, diagnostic = true) !== d) throw ActionError("STALE_SCREEN", "预检实例变化")
        val report = DisplayGuard.report(d)
        val env = litEnvironment()
        val sideOn = VScreenAwake.stateOf(d)?.let { it == android.view.Display.STATE_ON }
        env.put("side_on", sideOn ?: org.json.JSONObject.NULL)
        val reason = LitPolicy.reason(empty, litAttempt == d.generation, report.optInt("actual_display_group",-1),
            report.optInt("main_display_group",-1), env.optBoolean("primary_on"),sideOn==true,
            env.optBoolean("device_unlocked"),env.optBoolean("developer_log_enabled"),VScreenAccessibilityService.getInstance()!=null)
        env.put("reason",reason).put("scope","Today search QA only").put("fallback_allowed",false)
        val advice = if (diagnostics) litCandidate(sid, d, original, reason) else null
        if (checkedScreen(sid, diagnostic = true) !== d || checked !== original || _state.value.operating)
            throw ActionError("STALE_SCREEN", "实例变化")
        env.put("authorization_notice", LitAdvice.notice).put("grants_authorization", false)
        if (advice != null) {
            env.put("candidate_reason", advice.reason).put("next_hint", LitAdvice.hint(advice.reason))
            advice.command?.let {
                if (litAttempt == d.generation) throw ActionError("STALE_OR_USED", LitAdvice.stale)
                env.put("requires_new_consent", true).put("launch_candidate", it).put("launch_template", "launch <package> --lit-only ${d.displayId} ${d.generation} --confirmed")
            }
        } else if (reason == "CHECK_AT_DISPATCH") {
            env.put("launch_template", "launch <package> --lit-only ${d.displayId} ${d.generation} --confirmed")
                .put("next_hint", "同会话 display-diagnostics；模板不是可执行候选。")
        } else env.put("next_hint", LitAdvice.hint(reason))
        return report.put("lit_environment",env).put("check_only",true).put("created",false).put("empty",empty)
            .put("instance_match",true).put("service_connected",true).put("service_tasks_api",true)
    }
    @Volatile private var checked: Checked? = null
    @Volatile private var litAttempt: Long? = null
    private class LocalPermit(val pkg:String, val at:Long)
    private val localPermit = java.util.concurrent.atomic.AtomicReference<LocalPermit?>(null)
    internal fun allowNextWork(pkg: String) {
        check(currentDisplay() == null && !_state.value.userStopped)
        localPermit.set(LocalPermit(pkg, SystemClock.elapsedRealtime()))
    }
    private class Work(val t:SearchTicket, val service:VScreenAccessibilityService, val controls:LitControls, var pending:Boolean=false)
    @Volatile private var workLease: Work? = null
    internal fun workAction(sid:String, a:List<String>):org.json.JSONObject {
        fun errorResult(code:String) = org.json.JSONObject().put("ok",false).put("code",code).put("dispatch_attempted",false)
        if (!LitPolicy.workArgs(a,"act")) return errorResult("INVALID_ARGS")
        val w = workLease ?: return errorResult("NO_GRANT")
        val t = w.t
        val d = t.pin.screen
        if (sid != t.pin.sid || a[3] != d.displayId.toString() || a[4] != d.generation.toString()) return errorResult("SESSION_MISMATCH")
        val body = a[1]
        return synchronized(inspectorUseLock) {
            if (!LitPolicy.workValid(SystemClock.elapsedRealtime()-t.at,workLease === w,w.pending,body))
                return@synchronized errorResult(if (w.pending && body != "clear") "CLEAR_FIRST" else "EXPIRED")
            fun guard() {
                check(workLease === w && SystemClock.elapsedRealtime()-t.at in 0L until 120000L)
                check(t.sample()==t.task && VScreenAccessibilityService.getInstance() === w.service)
                searchLights(d)
                check(checked === t.pin && workLease === w && !Thread.currentThread().isInterrupted)
            }
            try {
                val code = w.controls.perform(body,::guard)
                w.pending = code == "TYPE"
                org.json.JSONObject().put("ok",true).put("code",code + (if (code in listOf("TYPE","CLEAR")) "_VERIFIED" else "_ACCEPTED"))
                    .put("dispatch_attempted",true).put("clear_required",w.pending).put("mode","work")
                    .put("may_remain",w.pending).put("stage",w.controls.stage).put("edge_changed",w.controls.edgeChanged ?: org.json.JSONObject.NULL)
                    .put("forward_after",w.controls.forwardAfter ?: org.json.JSONObject.NULL)
                    .put("remaining_ms",(120000L - (SystemClock.elapsedRealtime()-t.at)).coerceAtLeast(0L))
                    .put("act_suffix","--work ${d.displayId} ${d.generation} --confirmed")
            } catch (_: Exception) {
                workLease = null
                errorResult("WORK_UNCONFIRMED").put("stage",w.controls.stage).put("dispatch_attempted",w.controls.attempted)
                    .put("may_remain",w.pending || (body.startsWith("type ") && w.controls.attempted))
            }
        }
    }
    internal fun workLaunch(sid:String, a:List<String>):org.json.JSONObject {
        if (!LitPolicy.workArgs(a,"launch")) return org.json.JSONObject().put("ok",false).put("code","INVALID_ARGS")
        return runLit(sid,listOf("lit-launch-test",a[1],a[3],a[4],a[5]),null,workMode=true)
    }
    private class SearchTicket(val pin: Checked, val pkg: String, val task: Int, val at: Long,
                               val sample: () -> Int?)
    @Volatile private var searchTicket: SearchTicket? = null

    private class FieldTicket(val launch: SearchTicket, val at: Long, service: VScreenAccessibilityService) {
        val source = java.lang.ref.WeakReference(service)
    }
    private val fieldTicket = java.util.concurrent.atomic.AtomicReference<FieldTicket?>(null)

    private fun searchFresh(t: SearchTicket, sid: String, service: VScreenAccessibilityService, observed: Int?, at: Long) {
        val pin = t.pin
        val d = pin.screen
        check(LitSearchPolicy.current(android.os.SystemClock.elapsedRealtime() - at, pin.sid, sid, t.task, observed))
        check(VScreenAccessibilityService.getInstance() === service && VScreenRemoteDisplay.liveBinder() === pin.remote)
        val s = _state.value
        check(acquireExistingOwned(sid) === d && d.rotation == pin.rotation && s.generation == d.generation &&
            s.displayId == d.displayId && !s.operating && !s.userStopped && s.takeoverSessionId == null &&
            s.privilege == Privilege.READY && !s.needsExplicitReconnect && checked === pin)
    }

    private fun searchLights(d: VScreenDisplay) {
        val dm = checkNotNull(ctx().getSystemService(android.hardware.display.DisplayManager::class.java))
        val keyguard = checkNotNull(ctx().getSystemService(android.app.KeyguardManager::class.java))
        check(dm.getDisplay(0)?.state == android.view.Display.STATE_ON &&
            VScreenAwake.stateOf(d) == android.view.Display.STATE_ON &&
            !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked)
        check(VScreenRemoteDisplay.focusDisplayIfConnected() == 0)
    }

    private fun org.json.JSONObject.litOptions(d: VScreenDisplay, steps: List<LitNav.Step>) =
        put("next_steps", org.json.JSONArray(steps.map { LitNav.command(it, d.displayId, d.generation) }))
            .put("requires_new_consent", steps.isNotEmpty())

    internal fun litSearchField(sid: String, args: List<String>): org.json.JSONObject {
        fun result(ok: Boolean, code: String) = org.json.JSONObject().put("ok", ok).put("code", code)
            .put("dispatch_attempted", false).put("may_remain", false)
        val grant = fieldTicket.get() ?: return result(false, "NO_GRANT")
        val t = grant.launch
        val d = t.pin.screen
        if (sid != t.pin.sid || !DisplayGuard.sessionValid("lit-launch-test", sid) ||
            !LitSearchQa.confirmed(args, d.displayId, d.generation)) return result(false, "INVALID_REQUEST")
        return synchronized(inspectorUseLock) {
            if (!fieldTicket.compareAndSet(grant, null)) return@synchronized result(false, "NO_GRANT")
            runFieldLocked(sid, grant)
        }
    }

    // Both routes consume their original ticket under inspectorUseLock before entering.
    private fun runFieldLocked(sid: String, grant: FieldTicket): org.json.JSONObject {
        val t = grant.launch
        val d = t.pin.screen
        val trial = LitSearchQa.Trial({ android.os.SystemClock.elapsedRealtime() }, { Thread.sleep(it) })
        var fieldStage = "ROUTE"
        fun result(ok: Boolean, code: String) = org.json.JSONObject().put("ok", ok).put("code", code)
            .put("dispatch_attempted", trial.attempted).put("may_remain", trial.attempted && !ok)
            .put("phase", trial.phase.name).put("write_attempted", trial.attempted)
            .put("write_confirmed", trial.writeConfirmed).put("clear_attempted", trial.clearAttempted)
            .put("clear_reads", trial.clearReads).put("incomplete_reads", trial.incompleteReads)
            .put("last_gap", trial.lastGap?.name ?: "NONE").put("timed_out", trial.timedOut)
            .put("clear_confirmed", trial.phase == LitSearchQa.Phase.DONE)
        return try {
            val service = checkNotNull(grant.source.get())
            check(LitPolicy.matches(t.pkg))
            val scope = LitSearchWindow(service, d.displayId, t.pkg)
            var original: android.view.accessibility.AccessibilityNodeInfo? = null
            lateinit var current: android.view.accessibility.AccessibilityNodeInfo
            fun fresh() {
                LitSearchQa.uninterrupted()
                check(DisplayGuard.sessionValid("lit-launch-test", sid) && litAttempt == d.generation)
                check(LitPolicy.matches(t.pkg) && VScreenStore.ruleFor(t.pkg) !in
                    setOf(VScreenStore.Rule.BLOCK, VScreenStore.Rule.READONLY))
                searchFresh(t, sid, service, t.task, grant.at)
            }
            fun sample() {
                fieldStage = "ROUTE"
                fresh()
                searchFresh(t, sid, service, t.sample(), grant.at)
            }
            fun guard() {
                fieldStage = "LIGHTS_FOCUS"
                searchLights(d)
                fieldStage = "SESSION"
                fresh()
            }
            fun readField(marked: Boolean): Boolean {
                repeat(2) { pass ->
                    val n = try { scope.field() } finally { fieldStage = scope.stage }
                    fieldStage = "FIELD_IDENTITY"
                    if (original == null) original = n
                    LitSearchQa.requireIdentity(original == n)
                    val ready = try { scope.fieldEcho(n, marked) } finally { fieldStage = scope.stage }
                    // Once observed, a regression is not an asynchronous old value.
                    if (!ready) {
                        check(pass == 0)
                        guard()
                        fieldStage = "FIELD_VALUE"
                        return false
                    }
                    current = n
                    sample()
                }
                try { scope.verifyField(current, marked) } finally { fieldStage = scope.stage }
                guard()
                return true
            }
            fun verify(marked: Boolean): Boolean {
                sample()
                guard()
                if (trial.phase != LitSearchQa.Phase.CLEAR_CONFIRM) return readField(marked)
                check(!marked)
                scope.pinClear(checkNotNull(original))
                try {
                    return readField(false)
                } catch (gap: LitSearchQa.Incomplete) {
                    // A gap is not evidence of an empty field. Recheck guards before waiting.
                    val gapStage = fieldStage
                    sample()
                    guard()
                    try {
                        try { scope.checkClearWitness() } finally { fieldStage = scope.stage }
                    } catch (_: LitSearchQa.Incomplete) {
                        // Witness refresh can also be stale. Keep the original gap; no nested retry.
                    }
                    guard()
                    fieldStage = gapStage
                    throw gap
                }
            }
            fun change(mark: Boolean): Boolean {
                fieldStage = "SET_TEXT"
                val bundle = android.os.Bundle().apply {
                    putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        if (mark) LitSearchQa.MARK else "")
                }
                LitSearchQa.uninterrupted()
                return current.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
            }
            trial.run(::verify, { change(true) }, { change(false) })
            navGrant = NavGrant(FieldTicket(t, android.os.SystemClock.elapsedRealtime(), service), LitNav.Step.CLOSE)
            result(true, "CLEARED_VERIFIED").litOptions(d, listOf(LitNav.Step.CLOSE))
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            val reason = when {
                Thread.currentThread().isInterrupted -> "INTERRUPTED"
                trial.timedOut -> "ECHO_TIMEOUT"
                failure is LitSearchQa.Conflict -> "IDENTITY_CONFLICT"
                failure is LitSearchQa.Incomplete -> failure.gap.name
                fieldStage == "FIELD_VALUE" -> "VALUE_UNCONFIRMED"
                else -> "CHECK_FAILED"
            }
            result(false, if (trial.attempted) "FIELD_UNCONFIRMED" else "CHECK_FAILED")
                .put("stage", if (trial.timedOut) "ECHO_TIMEOUT" else fieldStage)
                .put("last_stage", fieldStage).put("reason", reason)
        }
    }

    internal fun litAttemptActive() = litAttempt == _state.value.generation
    private class ReturnPin(val edge: LitNav.ReturnEdge, val viewport: Rect, list: AccessibilityNodeInfo) {
        // Equality witness only; never perform an action on a retained node.
        val witness = java.util.concurrent.atomic.AtomicReference<AccessibilityNodeInfo?>(list)
    }
    private class NavGrant(val ticket: FieldTicket, val next: LitNav.Step, val restore: ReturnPin? = null)
    @Volatile private var navGrant: NavGrant? = null

    internal fun litAct(sid: String, args: List<String>): org.json.JSONObject {
        var attempted = false
        fun result(ok: Boolean, code: String) = org.json.JSONObject().put("ok", ok).put("code", code)
            .put("dispatch_attempted", attempted)
        if (!LitNav.explicit(args)) return result(false, "LIT_ONLY_AND_CONFIRMATION_REQUIRED")
        val launch = searchTicket
        val grant = navGrant
        val t = launch ?: grant?.ticket?.launch ?: return result(false, "NO_ACTIVE_NAV_GRANT")
        val d = t.pin.screen
        if (sid != t.pin.sid || !DisplayGuard.sessionValid("lit-launch-test", sid))
            return result(false, "SESSION_MISMATCH")
        val step = LitNav.parse(args, d.displayId, d.generation)
            ?: return result(false, "EXPECTED_EXACT_STEP_LIT_ONLY_SCREEN_GENERATION_CONFIRMED")
        if (launch != null) {
            if (step != LitNav.Step.SEARCH) return result(false, "SEARCH_REQUIRED")
            return synchronized(inspectorUseLock) {
                if (searchTicket !== launch) return@synchronized result(false, "GRANT_CHANGED")
                litSearchClick(sid, listOf(LitSearchPolicy.VERB, args[3], args[4], args[5]), nav = true)
            }
        }
        if (grant == null || !LitNav.accepts(grant.next, step, grant.restore?.edge?.direction)) return result(false, "WRONG_NAV_STEP")
        val restore = grant.restore
        if (restore != null && step != restore.edge.direction) return result(false, "WRONG_NAV_STEP")
        return synchronized(inspectorUseLock) {
            if (navGrant !== grant) return@synchronized result(false, "GRANT_CHANGED")
            navGrant = null // burn before checks, including failed or uncertain dispatch
            if (step == LitNav.Step.CHECK) return@synchronized runFieldLocked(sid, grant.ticket)
            var reason = "SOURCE_OR_TARGET_CHANGED"
            try {
                val service = checkNotNull(grant.ticket.source.get())
                check(LitPolicy.matches(t.pkg))
                val scope = LitSearchWindow(service, d.displayId, t.pkg)
                fun fresh(observed: Int?) {
                    reason = "STALE_OR_EXPIRED_BINDING"
                    searchFresh(t, sid, service, observed, grant.ticket.at)
                }
                fun sample() { fresh(t.task); fresh(t.sample()) }
                val closing = step == LitNav.Step.CLOSE
                fun locate() = try {
                    if (closing) scope.closeTarget() else scope.chatTarget()
                } catch (_: Exception) { throw ActionError(step.name + "_" + scope.stage, "nav scope") }
                sample()
                val first = locate()
                sample()
                val current = locate()
                reason = "TARGET_CHANGED"
                check(first == current)
                sample()
                val last = locate()
                reason = "TARGET_CHANGED"
                check(last == current)
                reason = "LIGHT_OR_FOCUS_CHANGED"
                searchLights(d)
                fresh(t.task)
                val action = if (closing) android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
                    else if (step == LitNav.Step.UP) android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    else android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                if (!closing && last.first.actionList.none { it.id == action }) return@synchronized result(false,if(step == LitNav.Step.UP) "AT_BACKWARD_LIMIT" else "AT_FORWARD_LIMIT")
                val beforeScroll = if (closing) null else scope.anchors(last.first)
                val beforeEdges = beforeScroll?.let { scope.edges(last.first, it.first) }
                if (beforeEdges != null) {
                    check(last.first.actionList.any { it.id == action })
                    if (restore != null) {
                        reason = "RESTORE_BASELINE_CHANGED"
                        val witness = checkNotNull(restore.witness.getAndSet(null))
                        check(witness.windowId == last.first.windowId && witness == last.first &&
                            restore.viewport == checkNotNull(beforeScroll).first && restore.edge.permits(step, beforeEdges))
                    }
                }
                sample()
                searchLights(d)
                fresh(t.task)
                if (beforeScroll != null) {
                    check(scope.edges(last.first, beforeScroll.first) == beforeEdges)
                    searchLights(d)
                    fresh(t.task)
                }
                val actual = action
                attempted = true
                val accepted = last.first.performAction(actual)
                sample()
                if (!accepted) return@synchronized result(false, "NAV_UNCONFIRMED")
                if (closing) {
                    Thread.sleep(550)
                    sample()
                    scope.validate(scope.find())
                }
                val reply = result(true, if (closing) "CLOSE_VERIFIED" else "SCROLL_ACCEPTED").put("action",actual)
                if (beforeScroll != null) {
                    Thread.sleep(650)
                    sample()
                    val afterList = locate().first
                    check(afterList == last.first)
                    val after = scope.anchors(afterList)
                    check(beforeScroll.first == after.first)
                    val from = checkNotNull(beforeEdges)
                    val to = scope.edges(afterList, after.first)
                    val deltas = beforeScroll.second.mapNotNull { (node,rect) ->
                        val b = after.second[node] ?: return@mapNotNull null
                        if (rect.left == b.left && rect.width()==b.width() && rect.height()==b.height()) b.top - rect.top else null
                    }
                    sample()
                    val settled = locate().first
                    check(settled == afterList && scope.edges(settled, after.first) == to)
                    sample()
                    searchLights(d)
                    fresh(t.task)
                    val edge = LitNav.edgeChanged(step, from, to)
                    val offer = LitNav.ReturnEdge.offer(step, from, to, restore != null)
                    reply.put("position_verified",LitNav.moved(deltas,step == LitNav.Step.UP))
                        .put("shared_anchors",deltas.size)
                        .put("forward_available_before", from.forward).put("forward_available_after", to.forward)
                        .put("backward_available_before", from.backward).put("backward_available_after", to.backward)
                        .put("edge_changed", edge).put("restore_available", offer != null)
                    if (restore != null) {
                        val restored = restore.edge.restored(step, from, to)
                        reply.put("original_edge_restored", restored).put("ok", restored)
                            .put("code", if (restored) "ORIGINAL_EDGE_RESTORED" else "RESTORE_UNCONFIRMED")
                    } else if (offer != null) {
                        val pin = ReturnPin(offer, Rect(after.first), settled)
                        val ticket = FieldTicket(t, SystemClock.elapsedRealtime(), service)
                        check(mainHandler.postDelayed({ pin.witness.set(null) }, 30001L))
                        reply.put("restore_step", offer.direction.body)
                        navGrant = NavGrant(ticket, offer.direction, pin)
                    }
                }
                LitNav.next(step, accepted)?.let { next ->
                    navGrant = NavGrant(FieldTicket(t, android.os.SystemClock.elapsedRealtime(), service), next)
                }
                val issued = navGrant
                reply.litOptions(d, if (issued == null) emptyList() else LitNav.options(issued.next, issued.restore?.edge?.direction))
            } catch (e: Exception) {
                result(false, if (attempted) "NAV_UNCONFIRMED" else ((e as? ActionError)?.code ?: reason))
            }
        }
    }

    internal fun litSearchClick(sid: String, args: List<String>, nav: Boolean = false): org.json.JSONObject {
        val out = org.json.JSONObject()
        var attempted = false
        fun result(ok: Boolean, code: String) = out.put("ok", ok).put("code", code).put("dispatch_attempted", attempted)
        // A request queued before a successful launch cannot use its future grant.
        val t = searchTicket ?: return result(false, "NO_GRANT")
        val pin = t.pin
        val d = pin.screen
        if (sid != pin.sid || !DisplayGuard.sessionValid("lit-launch-test", sid) ||
            !LitSearchPolicy.confirmed(args, d.displayId, d.generation)) return result(false, "INVALID_REQUEST")
        return synchronized(inspectorUseLock) {
            if (searchTicket !== t) return@synchronized result(false, "NO_GRANT")
            searchTicket = null
            try {
                val service = checkNotNull(VScreenAccessibilityService.getInstance())
                fun fresh(observed: Int?) = searchFresh(t, sid, service, observed, t.at)
                check(LitPolicy.matches(t.pkg))
                fresh(t.task)
                fresh(t.sample())
                val scope = LitSearchWindow(service, d.displayId, t.pkg)
                fun locate() = try { scope.find().also { scope.validate(it) } } catch (_: Exception) {
                    throw ActionError("SEARCH_" + scope.stage, "search scope")
                }
                val first = locate()
                fresh(t.sample())
                val node = locate()
                check(node == first)
                fresh(t.sample())
                scope.validate(node)
                searchLights(d)
                fresh(t.task)
                attempted = true
                val accepted = node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                fresh(t.sample())
                if (accepted) {
                    val ticket = FieldTicket(t, android.os.SystemClock.elapsedRealtime(), service)
                    if (nav) {
                        val choice = checkNotNull(LitNav.next(LitNav.Step.SEARCH, accepted))
                        navGrant = NavGrant(ticket, choice)
                        result(true, "CLICK_ACCEPTED").litOptions(d, LitNav.options(choice))
                    } else {
                        fieldTicket.set(ticket)
                        result(true, "CLICK_ACCEPTED").put("next_steps", org.json.JSONArray().put(
                            "${LitSearchQa.VERB} ${d.displayId} ${d.generation} --confirmed")).put("requires_new_consent", true)
                    }
                } else result(false, "CLICK_UNCONFIRMED")
            } catch (e: Exception) {
                result(false, if (attempted) "CLICK_UNCONFIRMED" else ((e as? ActionError)?.code ?: "CHECK_FAILED"))
            }
        }
    }
    internal fun litPicker(pkg: String, id: Int, generation: Long): String = synchronized(inspectorUseLock) {
        manualTicketForManagement()
        val d = acquireExistingOwned(MANUAL_DISPLAY_OWNER)
        if (id != d.displayId || generation != d.generation) throw ActionError("STALE_SCREEN", "副屏已变化，请重新选择")
        val result = runLit(MANUAL_DISPLAY_OWNER, listOf("lit-launch-test",pkg,id.toString(),generation.toString(),"--confirmed"), d)
        if (!result.optBoolean("ok")) throw ActionError(result.optString("code"),
            result.optString("code") + if (result.optBoolean("dispatch_attempted")) "：已发出请求，请核对落点，不要重试" else "：未启动。请确认已解锁、两屏亮起、副屏为空且详细日志已开启")
        "已确认应用在副屏，未启用熄屏运行"
    }
    internal fun litLaunchTest(sid: String, args: List<String>, fromLitOnly: Boolean = false): org.json.JSONObject = runLit(sid,args,null,fromLitOnly)
    private fun runLit(sid: String, args: List<String>, manual: VScreenDisplay?, fromLitOnly: Boolean = false, workMode: Boolean = false): org.json.JSONObject = synchronized(inspectorUseLock) {
        var sent = false
        fun fail(code: String): Nothing = throw ActionError(code, code)
        val out = org.json.JSONObject().put("strict_background_ready",false).put("fallback_allowed",false)
        try {
            if (!LitPolicy.valid(args) || !DisplayGuard.sessionValid("lit-launch-test",sid)) fail("INVALID_ARGS")
            val pkg = args[1]
            val permit = localPermit.get()
            val local = workMode && !LitPolicy.matches(pkg)
            if (local) {
                if (permit == null || permit.pkg != pkg || SystemClock.elapsedRealtime()-permit.at !in 0L until 120000L) fail("LOCAL_APP_CONSENT_REQUIRED")
            } else if (!LitPolicy.matches(pkg)) fail("NOT_TEST_TARGET")
            val pin = if (manual == null) checked ?: fail("PREFLIGHT_REQUIRED") else
                Checked(sid,manual,manual.rotation,DisplayGuard.verifyRemote(manual))
            val d = manual ?: checkedScreen(sid, diagnostic = true)
            if (args[2] != d.displayId.toString() || args[3] != d.generation.toString() || litAttempt == d.generation) fail("STALE_OR_USED")
            fun verify() {
                val s = _state.value
                if (manual != null) {
                    manualTicketForManagement()
                    if (acquireExistingOwned(sid) !== manual || d.rotation != pin.rotation ||
                        DisplayGuard.verifyRemote(d) !== pin.remote || s.generation != d.generation || s.displayId != d.displayId) fail("STALE_SCREEN")
                } else if (sid == MANUAL_DISPLAY_OWNER || checked !== pin || checkedScreen(sid, diagnostic = true) !== d ||
                    manuallyOpened() || inspectorViewing()) fail("STALE_SCREEN")
                if (s.userStopped || s.takeoverSessionId != null || s.operating ||
                    s.privilege != Privilege.READY || s.needsExplicitReconnect || holds > 0 ||
                    relay.reserved() != null || relay.count() > 0 ||
                    !com.kilon.agentvscreen.host.DevilLog.isEnabled()) fail("TEST_UNAVAILABLE")
                if (pkg == ctx().packageName || VScreenShell.isProtected(pkg) || VScreenStore.ruleFor(pkg) in setOf(VScreenStore.Rule.BLOCK, VScreenStore.Rule.READONLY)) fail("APP_BLOCKED")
                if (workMode) {
                    val info = ctx().packageManager.getApplicationInfo(pkg,0)
                    if (!info.enabled || (info.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_SUSPENDED)) != 0 || VScreenAccessibilityService.getInstance()==null) fail("APP_BLOCKED")
                }
                val g = GroupEvidence.inspect(d)
                val primary = ctx().getSystemService(android.hardware.display.DisplayManager::class.java)?.getDisplay(0)
                val unlocked = ctx().getSystemService(android.app.KeyguardManager::class.java)?.let { !it.isKeyguardLocked && !it.isDeviceLocked } == true
                if (!LitPolicy.allowed(g.group, g.main, primary?.state == android.view.Display.STATE_ON,
                        VScreenAwake.stateOf(d) == android.view.Display.STATE_ON, unlocked)) fail("LIT_CONDITIONS_REQUIRED")
            }
            val history = RouteHistory()
            fun sample(after: Boolean): Int? {
                verify()
                val main = VScreenRemoteDisplay.listTasksIfConnected(0) ?: fail("MAIN_UNKNOWN")
                if (main.any { it.pkg == pkg || it.component?.substringBefore('/') == pkg }) fail("TARGET_ON_MAIN")
                val side = VScreenRemoteDisplay.listTasksIfConnected(d.displayId) ?: fail("SIDE_UNKNOWN")
                val facts = VScreenRemoteDisplay.routeSnapshot(pin.remote,d.displayId) ?: fail("ROUTE_UNKNOWN")
                history.accept(facts, after)?.let { fail(it) }
                if (main.map { it.taskId }.toSet() != facts.main || side.map { it.taskId }.toSet() != facts.side) fail("ROUTE_CHANGED")
                if (!after && side.isNotEmpty()) fail("DISPLAY_NOT_EMPTY")
                if (after && side.singleOrNull()?.let { it.taskId == facts.target && it.visible && it.pkg == pkg } != true) fail("LANDING_UNKNOWN")
                verify()
                if (VScreenRemoteDisplay.focusDisplayIfConnected() != 0) fail("FOCUS_UNKNOWN")
                return facts.target
            }
            verify()
            val component = VScreenShell.resolveLauncher(pkg) ?: fail("APP_NOT_FOUND")
            if (!component.startsWith("$pkg/") || !component.substringAfter('/').matches(Regex("[A-Za-z0-9_.]+"))) fail("BAD_COMPONENT")
            sample(false)
            if (workMode) litRouteProblem(pin,pkg)?.let { fail(it) }
            if (local && (permit == null || SystemClock.elapsedRealtime()-permit.at !in 0L until 120000L || !localPermit.compareAndSet(permit,null))) fail("LOCAL_APP_CONSENT_REQUIRED")
            verify()
            searchTicket=null; fieldTicket.set(null); navGrant=null; workLease=null
            litAttempt = d.generation
            sent = true
            val r = VScreenShell.run(arrayOf("am","start","-W","--display",d.displayId.toString(),"-f","0x18000000","-a","android.intent.action.MAIN","-c","android.intent.category.LAUNCHER","-n",component),15000L)
            val target = sample(true)
            if (r.exitCode != 0 || !r.combined.contains("Status: ok")) fail("RESULT_UNCONFIRMED")
            Thread.sleep(750)
            if (sample(true) != target) fail("TARGET_CHANGED")
            out.put("ok",true).put("display_id",d.displayId).put("landing_samples",2)
            // Retain the original verifier and route history, never a node or page.
            if (workMode) {
                val svc = checkNotNull(VScreenAccessibilityService.getInstance())
                val t = SearchTicket(pin,pkg,checkNotNull(target),SystemClock.elapsedRealtime()) { sample(true) }
                val w = Work(t,svc,LitControls(svc,d.displayId,pkg))
                workLease = w
                mainHandler.postDelayed({ if (workLease === w) workLease = null },120000L)
                out.put("mode","work").put("ttl_ms",120000).put("act_suffix","--work ${d.displayId} ${d.generation} --confirmed")
            } else if (fromLitOnly && manual == null && target != null && target > 0 && checked === pin) {
                out.litOptions(d, listOf(LitNav.Step.SEARCH))
                searchTicket = SearchTicket(pin, pkg, target, android.os.SystemClock.elapsedRealtime()) { sample(true) }
            }
        } catch (e: Exception) {
            out.put("ok",false).put("code",(e as? ActionError)?.code ?: "LIT_TEST_FAILED")
        }
        out.put("dispatch_attempted",sent)
    }

    /** A preflight never adopts, evicts, launches, repairs settings or switches an existing screen. */
    internal fun preflight(sid: String, landscape: Boolean?): org.json.JSONObject = synchronized(inspectorUseLock) {
        synchronized(lock) {
            fun checkAvailable() {
                val s = _state.value
                if (!s.enabled || s.connection != Connection.READY || s.privilege != Privilege.READY || s.needsExplicitReconnect)
                    throw ActionError("NOT_CONNECTED", "请先由用户确认后台连接")
                if (s.userStopped || s.takeoverSessionId != null || s.operating || holds > 0 || inspectorViewing() ||
                    manuallyOpened() || relay.reserved() != null || relay.count() > 0 || tasks.keys.any { it != sid } ||
                    (s.ownerSessionId != null && s.ownerSessionId != sid)) throw ActionError("PREFLIGHT_BUSY", "当前不可预检，不会抢占")
            }
            checkAvailable()
            val old = currentDisplay()
            if (old != null && _state.value.ownerSessionId != sid) throw ActionError("PREFLIGHT_BUSY", "不接管现有副屏")
            if (old == null && _state.value.displayId != null) throw ActionError("STALE_SCREEN", "等待副屏释放完成")
            checked = null
            val d = old ?: run {
                val existing = VScreenRemoteDisplay.list().getOrElse { throw ActionError("SERVICE_LIST_FAILED", DisplayGuard.errorStage(it.message)) }
                if (existing.isNotEmpty()) throw ActionError("REMOTE_DISPLAY_EXISTS", "服务仍有副屏，未接管或清理")
                val (a,b,dpi) = screenSizeFor(ctx())
                val w = if (landscape == null) a else if (landscape) maxOf(a,b) else minOf(a,b)
                val h = if (landscape == null) b else if (landscape) minOf(a,b) else maxOf(a,b)
                val created = VScreenDisplay.create(ctx(), "atvsx-preflight", w, h, dpi, strict=true).getOrElse {
                    throw ActionError("STRICT_CREATE_FAILED", DisplayGuard.errorStage(VScreenDisplay.lastRemoteError))
                }
                try {
                    DisplayGuard.verifyRemote(created)
                    if (VScreenRemoteDisplay.listTasksIfConnected(created.displayId)?.isEmpty() != true)
                        throw ActionError("EMPTY_SCREEN_UNVERIFIED", "不能确认空副屏")
                    checkAvailable()
                    setupGeometry(created)
                    checkAvailable()
                } catch (e: Throwable) { created.release(); throw e }
                adoptTried = true
                display = created
                rememberHostPid()
                _state.update { it.copy(displayId=created.displayId, generation=created.generation, ownerSessionId=sid, idle=true, note="预检建屏，未启动应用") }
                scheduleIdleRelease()
                runCatching { VScreenShell.hideImeOn(ctx(), created.displayId) }
                created
            }
            if (landscape != null && nativeLandscape(d) != landscape) throw ActionError("ORIENTATION_MISMATCH", "预检不会重建已有副屏")
            val remote = DisplayGuard.verifyRemote(d)
            val list = VScreenRemoteDisplay.listTasksIfConnected(d.displayId) ?: throw ActionError("TASKS_UNAVAILABLE", "无法核对任务列表")
            checkAvailable()
            if (acquireExistingOwned(sid) !== d) throw ActionError("STALE_SCREEN", "实例变化")
            if (list.isNotEmpty()) throw ActionError("DISPLAY_NOT_EMPTY", "现有副屏有任务，未授权启动")
            if (VScreenRemoteDisplay.liveBinder() !== remote) throw ActionError("SERVICE_CHANGED", "服务已更换")
            checked = Checked(sid,d,d.rotation,remote)
            DisplayGuard.report(d).put("created",old == null).put("empty",list.isEmpty())
        }
    }
    internal fun checkedScreen(sid: String, diagnostic: Boolean = false): VScreenDisplay {
        val pin = checked ?: throw ActionError("PREFLIGHT_REQUIRED", "先执行 screen-preflight，不会自动创建受限副屏")
        val d = pin.screen
        if (pin.sid != sid) throw ActionError("PREFLIGHT_REQUIRED", "需要当前会话独立预检")
        if (DisplayGuard.verifyRemote(d) !== pin.remote) throw ActionError("SERVICE_CHANGED", "重新核对副屏服务")
        val s = _state.value
        if (!diagnostic) GroupEvidence.requireIsolated(d)
        if (checked !== pin || pin.rotation != d.rotation || s.userStopped || s.takeoverSessionId != null ||
            s.generation != d.generation || s.displayId != d.displayId || acquireExistingOwned(sid) !== d)
            throw ActionError("STALE_SCREEN", "预检实例失效")
        return d
    }

    private fun acquireInner(sessionId: String?, create: Boolean, landscape: Boolean?, scale: Double): VScreenDisplay {
        val sid = sessionId?.takeIf { it.isNotEmpty() }
            ?: throw ActionError("NO_SESSION", "没有会话（请求头 X-VScreen-Session）")
        requireDisplayConnection(explicitLocal = false)
        synchronized(lock) {
            val cur = display
            syncRelay()
            val s = _state.value
            if (cur != null && !cur.released) {
                val reserved = relay.reserved()
                if (reserved != null && reserved != sid) throw ActionError("RESERVED", "正在为队首保留；queue request 加入等待，queue status 查进度")
                if (manuallyOpened()) throw ActionError("BUSY", "用户正在手动使用副屏；请用户在 ATVSX 点击“保留页面并交给 AI”后再接手")
                if (s.takeoverSessionId != null && s.ownerSessionId != sid) throw busy(s.ownerSessionId)
                if (s.ownerSessionId == sid && reserved == null) {
                    cancelIdleRelease()
                    if (s.idle) _state.update { it.copy(idle = false) }
                    return cur
                }
                val ownerBusy = s.ownerSessionId != null && s.ownerSessionId != sid && tasks.containsKey(s.ownerSessionId)
                if (ownerBusy || holds > 0 || inspectorViewing() || s.operating || !s.idle) throw busy(s.ownerSessionId)
                if (s.userStopped) throw ActionError("USER_STOPPED", userStoppedMessage())
                // The other session's screen is only idling (or its owner is gone): take it over
                // as it is, page included. Never build a second screen next to it.
                cancelIdleRelease()
                checked = null
                relay.acquired(sid)
                val prev = s.ownerSessionId
                if (!tasks.containsKey(sid)) tasks[sid] = TaskInfo(sid)
                _state.update {
                    it.copy(ownerSessionId = sid, idle = false, takeoverSessionId = null,
                        note = "接手了上一轮留下的副屏（display ${cur.displayId}）")
                }
                AppLogger.info(TAG, "session $sid took over idle display ${cur.displayId} from $prev")
                return cur
            }
        }
        synchronized(lock) {
            val cur = display
            val s = _state.value
            if (cur != null && !cur.released) {
                if (s.ownerSessionId != sid) throw busy(s.ownerSessionId)
                return cur
            }
            // A previous Minis process may have left its screen in the Shizuku service: adopt it.
            if (!adoptTried) {
                adoptTried = true
                val existing = VScreenRemoteDisplay.list().getOrNull().orEmpty()
                // No screen survived a Minis crash: settings saved for it are stale, put them back first.
                if (existing.isEmpty()) runCatching { VScreenDownscale.restoreAll() }
                existing.drop(1).forEach { runCatching { VScreenRemoteDisplay.release(it.displayId) } }
                existing.firstOrNull()?.let { e ->
                    runCatching { VScreenDisplay.adopt(e) }
                        .onFailure { AppLogger.warning(TAG, "adopt failed: ${it.message}"); runCatching { VScreenRemoteDisplay.release(e.displayId) } }
                        .getOrNull()
                }?.let { d ->
                    display = d
                    setupGeometry(d)
                    if (!tasks.containsKey(sid)) tasks[sid] = TaskInfo(sid)
                    val prevPid = runCatching { prefs.getInt(K_HOST_PID, 0) }.getOrDefault(0)
                    val why = "ATVSX 进程重启过（${if (prevPid > 0) "原进程 $prevPid，" else ""}现进程 ${android.os.Process.myPid()}），" +
                        "上一轮的任务已中断：副屏上的页面、计数和计划都可能和你记得的不一样"
                    tasks[sid]?.let { it.rereadRequired = true; it.rereadReason = why }
                    hostRestartNote = why
                    rememberHostPid()
                    _state.update {
                        it.copy(displayId = d.displayId, generation = d.generation, ownerSessionId = sid, idle = false,
                            note = "接回了上次留下的副屏（$why）")
                    }
                    AppLogger.info(TAG, "adopted display ${d.displayId} for $sid")
                    if (needsAwake()) VScreenAwake.kick("接回副屏")
                    return d
                }
            }
            if (!create) throw ActionError("NO_SCREEN", "当前没有副屏，先查 connection-status，获准后用命名会话 screen-preflight")
            val (w0, h0, dpi) = screenSizeFor(ctx(), scale)
            // Build the screen in the app's own orientation: a landscape app on a landscape screen
            // never rotates it, so its window, surface and our frames all have one size.
            val (w, h) = when (landscape) { true -> maxOf(w0, h0) to minOf(w0, h0); false -> minOf(w0, h0) to maxOf(w0, h0); null -> w0 to h0 }
            val d = VScreenDisplay.create(ctx(), "minis-background-$sid".take(48), w, h, dpi, strict=true).getOrElse {
                _state.update { st -> st.copy(note = it.message) }
                throw ActionError("CREATE_FAILED", it.message ?: "创建虚拟显示屏失败")
            }
            try { DisplayGuard.verifyRemote(d) } catch (e: Throwable) { d.release(); throw e }
            display = d
            setupGeometry(d)
            rememberHostPid()
            if (!tasks.containsKey(sid)) tasks[sid] = TaskInfo(sid)
            _state.update {
                it.copy(displayId = d.displayId, generation = d.generation, ownerSessionId = sid, idle = false, note = null)
            }
            // Keyboard must never pop up on the user's screen for this display.
            val ime = runCatching { VScreenShell.hideImeOn(ctx(), d.displayId) }.getOrNull()
            if (ime != null && !ime.ok) AppLogger.warning(TAG, ime.message)
            if (needsAwake()) VScreenAwake.kick("创建副屏")
            return d
        }
    }

    // ── orientation / size ─────────────────────────────────────────────────

    private val mapperInstalled = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Wire a new screen: preview size follows its upright size; input goes through its frame->input map. */
    private fun setupGeometry(d: VScreenDisplay) {
        if (mapperInstalled.compareAndSet(false, true)) {
            VScreenShell.mapper = { id, x, y -> display?.takeIf { it.displayId == id && !it.released }?.toInput(x, y) ?: (x to y) }
        }
        d.onGeometryChanged = {
            _state.update { st -> if (display === d) st.copy(screenWidth = d.width, screenHeight = d.height) else st }
            AppLogger.info(TAG, "display ${d.displayId}: rotation ${d.rotation * 90}°, frame ${d.width}x${d.height}, input ${d.inputWidth}x${d.inputHeight}, turn ${d.bufferTurn}°")
        }
        if (!d.watchRotation(ctx())) syncRotation(d)
        _state.update { it.copy(screenWidth = d.width, screenHeight = d.height) }
    }

    /** Ask the system for the display's rotation and logical size now (service first, then DisplayManager). */
    fun syncRotation(d: VScreenDisplay) {
        if (d.shellOwned) {
            VScreenRemoteDisplay.rotation(d.displayId).getOrNull()?.let { (r, w, h) -> d.setRotation(r, w, h); return }
        }
        val dm = ctx().getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager ?: return
        val disp = runCatching { dm.getDisplay(d.displayId) }.getOrNull() ?: return
        val pt = android.graphics.Point()
        @Suppress("DEPRECATION") runCatching { disp.getRealSize(pt) }
        d.setRotation(disp.rotation, pt.x, pt.y)
    }

    /** Last orientation check per display: rotation -> scores, for `screen info`. */
    @Volatile var lastCalibration: org.json.JSONObject? = null
        private set

    /**
     * Before an action: current rotation, and (once per rotation) which way up the turned frame
     * really is, judged by how much text OCR can read in each candidate: the default turn, the
     * default turn + 180°, and no turn (a system that letterboxes instead of rotating).
     */
    fun ensureUpright(d: VScreenDisplay, force: Boolean = false) {
        syncRotation(d)
        if (d.turnOverride != null) return
        val rot = d.rotation
        if (rot == 0) return
        if (!force && d.calibrated.contains(rot)) return
        d.requestFreshFrame()
        val since = SystemClock.elapsedRealtime()
        val frame = d.awaitFrameAfter(since, 1_500) ?: return
        val cur = frame.copy(Bitmap.Config.ARGB_8888, false) ?: return
        try {
            val turn = d.bufferTurn
            val sCur = VScreenGame.uprightScore(cur)
            val flipped = VScreenGame.turned(cur, 180)
            val sFlip = VScreenGame.uprightScore(flipped).also { if (flipped !== cur) flipped.recycle() }
            // Undo the current turn to get the raw surface picture.
            val raw = VScreenGame.turned(cur, (360 - turn) % 360)
            val sRaw = if (turn % 180 != 0) VScreenGame.uprightScore(raw) else -1
            if (raw !== cur) raw.recycle()
            val best = maxOf(sCur, sFlip, sRaw)
            var decision = "keep"
            if (best >= 6) {
                when {
                    sRaw == best && sRaw > sCur * 1.5 && sRaw > sFlip * 1.5 -> { d.noTurn = !d.noTurn; d.flip180 = false; decision = "no_turn" }
                    sFlip == best && sFlip > sCur * 1.5 -> { d.flip180 = !d.flip180; decision = "flip180" }
                }
            }
            if (best >= 6 || force) d.calibrated.add(rot)
            if (decision != "keep") { d.requestFreshFrame(); d.onGeometryChanged?.invoke() }
            lastCalibration = org.json.JSONObject().put("rotation", rot * 90).put("score_current", sCur).put("score_flipped", sFlip)
                .put("score_unturned", sRaw).put("decision", decision).put("turn_now", d.bufferTurn)
                .put("note", if (best < 6) "画面上可读的文字太少，暂按默认方向；有文字后会再校准，或用 screen rotate 固定" else "按可读文字量选择方向")
            AppLogger.info(TAG, "orientation check display ${d.displayId}: $lastCalibration")
        } finally { cur.recycle() }
    }

    /** Size for a new screen: the main screen, or the `screen size` override (same density). */
    private fun screenSizeFor(context: Context, scale: Double = 1.0): Triple<Int, Int, Int> {
        val (w, h, dpi) = mainScreenMetrics(context)
        val pref = if (::prefs.isInitialized) prefs.getString(K_SCREEN_SIZE, null) else null
        val (bw, bh) = parseSize(pref, w, h) ?: (w to h)
        // (A 1080p cap was tried against vendor downscaling and did not help: the ratio is per app.)
        val k = scale
        fun even(x: Double) = (Math.round(x).toInt() / 2) * 2
        return Triple(even(bw * k), even(bh * k), Math.round(dpi * k).toInt().coerceAtLeast(120))
    }

    /** "16:9" / "20:9" / "4:3" keep the short side; "WxH" exact; "phone"/"native"/null = main screen. Portrait (natural) order. */
    fun parseSize(v: String?, mw: Int, mh: Int): Pair<Int, Int>? {
        if (v.isNullOrBlank() || v == "phone" || v == "reset") return null
        val short = minOf(mw, mh)
        Regex("^(\\d+(?:\\.\\d+)?):(\\d+(?:\\.\\d+)?)$").find(v)?.let { m ->
            val a = m.groupValues[1].toDouble(); val b = m.groupValues[2].toDouble()
            if (a <= 0 || b <= 0) return null
            val ratio = maxOf(a, b) / minOf(a, b)
            if (ratio < 1.0 || ratio > 3.0) return null
            val long = (short * ratio).toInt() and 1.inv()
            return short to long
        }
        Regex("^(\\d{3,4})x(\\d{3,4})$").find(v)?.let { m ->
            val a = m.groupValues[1].toInt(); val b = m.groupValues[2].toInt()
            if (a < 320 || b < 320 || a > 4096 || b > 4096) return null
            return minOf(a, b) to maxOf(a, b)
        }
        return null
    }

    fun screenSizePref(): String? = if (::prefs.isInitialized) prefs.getString(K_SCREEN_SIZE, null) else null

    /** `screen size`: remember the size and release the screen so the next launch rebuilds it. */
    fun setScreenSize(sessionId: String?, v: String?) {
        if (!::prefs.isInitialized) return
        if (v == null || v == "phone" || v == "reset") prefs.edit().remove(K_SCREEN_SIZE).apply()
        else prefs.edit().putString(K_SCREEN_SIZE, v).apply()
        if (sessionId != null && _state.value.ownerSessionId == sessionId) releaseScreen("副屏尺寸改为 ${v ?: "跟随手机"}，下次 launch 时按新尺寸重建")
    }

    /** Set by the transport: when the owner's turn ends ("它的上一条命令 40 秒前结束，再安静 2 分 20 秒自动让出"). */
    @Volatile var describeOwner: (String) -> String = { "" }

    /** 1.1: BUSY says who owns the screen, when it will be free by itself, and how the owner frees it now. */
    private fun busy(owner: String?): ActionError = ActionError("BUSY",
        "副屏现在归会话“${owner ?: "?"}”" + (owner?.let { describeOwner(it) } ?: "") +
            "。要现在接手：queue request 说明用途，原会话 done 后用 queue status 查预约，ready 时 claim")

    fun mainMetrics(): Triple<Int, Int, Int>? = appContext?.let { mainScreenMetrics(it) }

    /** True when the screen was built landscape (wider than tall) before any rotation. */
    fun nativeLandscape(d: VScreenDisplay): Boolean = d.physWidth > d.physHeight

    /**
     * Rebuild this session's screen natively in [landscape] orientation (the app on it is closed).
     * Used when an app would otherwise rotate the screen in place, which can leave its window or
     * surface sized for the old orientation (content cut off on the right/bottom, or squeezed).
     */
    fun rebuild(sessionId: String?, landscape: Boolean, scale: Double = 1.0, reason: String? = null): VScreenDisplay {
        val sid = sessionId?.takeIf { it.isNotEmpty() } ?: throw ActionError("NO_SESSION", "没有会话（请求头 X-VScreen-Session）")
        synchronized(lock) {
            val s = _state.value
            syncRelay()
            if (display != null && (s.ownerSessionId != sid || relay.reserved()!=null))
                throw busy(s.ownerSessionId)
        }
        releaseScreen(reason ?: if (landscape) "按横屏重建副屏（应用横屏运行，避免旋转导致画面溢出/拉伸）" else "按竖屏重建副屏")
        return acquire(sid, create = true, landscape = landscape, scale = scale)
    }

    // ── action log (diagnostics) ───────────────────────────────────────────

    /** One agent action as it happened: what, when, how long, and the verdict or error. No typed text. */
    class LogEntry(val atMs: Long, val sessionId: String, val generation: Long, val describe: String, val ok: Boolean,
                   val code: String?, val effect: String?, val verification: String?, val ms: Long, val read: Boolean) {
        /** v21: small screenshot taken right after the action (timeline), path inside the chat sandbox. */
        @Volatile var shot: String? = null
        /** v43: this action's number on the recording track (rewind's action #N). */
        @Volatile var trackN: Int? = null
    }
    private val actionLogBuf = ArrayDeque<LogEntry>()
    private const val LOG_MAX = 300

    /** v44: one log entry = one numbered mark on the recording track (its n is rewind's action:n). */
    private fun logAction(e: LogEntry, displayId: Int, startedMs: Long) = synchronized(actionLogBuf) {
        VScreenRecorder.mark(displayId, if (e.read) "read" else "action", e.describe, atMs = startedMs).takeIf { it > 0 }?.let { e.trackN = it }
        actionLogBuf.addLast(e)
        while (actionLogBuf.size > LOG_MAX) actionLogBuf.removeFirst()
    }

    /** The last [last] actions of [sessionId] (all sessions when null), oldest first. */
    /** v21: attach the timeline screenshot to [sessionId]'s newest action (taken within [withinMs]). */
    fun attachShot(sessionId: String, path: String, withinMs: Long = 120_000L) = synchronized(actionLogBuf) {
        val e = actionLogBuf.lastOrNull { it.sessionId == sessionId } ?: return@synchronized
        if (e.shot == null && !e.read && System.currentTimeMillis() - e.atMs < withinMs) e.shot = path
    }

    fun actionLog(sessionId: String?, last: Int): List<LogEntry> = synchronized(actionLogBuf) {
        actionLogBuf.filter { sessionId == null || it.sessionId == sessionId }.takeLast(last.coerceIn(1, LOG_MAX))
    }

    /** v42: when the last input action on a display started (epoch ms). */
    val actionStarted = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    /**
     * Run one agent action: takeover wait, generation check, the 操作中 badge, the IME guard and the log entry
     * (a numbered mark on the recording track). v49: no planner, no before/after judgement, no PLANNING_LIMIT.
     */
    @Throws(ActionError::class)
    fun <T> agentAction(
        sessionId: String?,
        expectedGeneration: Long?,
        isRead: Boolean,
        describe: String,
        freshPage: Boolean = false,
        strictReadOnly: Boolean = false,
        block: (VScreenDisplay) -> T,
    ): T {
        val sid = sessionId ?: throw ActionError("NO_SESSION", "没有会话（请求头 X-VScreen-Session）")
        if (_state.value.userStopped) throw ActionError("USER_STOPPED", userStoppedMessage())
        waitWhileTakenOver(sid)
        val d = if (strictReadOnly) acquireExistingOwned(sid) else acquire(sid, create = false)
        val startedMs = System.currentTimeMillis()
        val task = synchronized(lock) { tasks.getOrPut(sid) { TaskInfo(sid) } }
        // All user/generation/re-read checks are evaluated before the display-state gate. This is
        // an intentional ordering, not an atomic race-free guarantee: state may still change later.
        when (VScreenDisplayHealth.preActionBlock(
            userStopped = _state.value.userStopped,
            takeover = _state.value.takeoverSessionId == sid,
            generationMatches = expectedGeneration == null || expectedGeneration == d.generation,
            isRead = isRead,
            rereadRequired = task.rereadRequired,
            freshPage = freshPage,
        )) {
            VScreenDisplayHealth.PreActionBlock.USER_STOPPED -> throw ActionError("USER_STOPPED", userStoppedMessage())
            VScreenDisplayHealth.PreActionBlock.TAKEOVER -> throw ActionError("USER_TAKEOVER", "用户正在接管副屏，动作没有执行")
            VScreenDisplayHealth.PreActionBlock.STALE_GENERATION -> throw ActionError("STALE_SCREEN", "这个操作是针对旧副屏（第 $expectedGeneration 代）规划的，当前是第 ${d.generation} 代。动作没有执行")
            VScreenDisplayHealth.PreActionBlock.REREAD -> {
                val why = task.rereadReason
                if (why != null) throw ActionError("HOST_RESTARTED", "$why。动作没有执行：看清现在的画面再继续，不要假设上一轮的步骤已经完成")
                throw ActionError("REREAD_REQUIRED", "用户刚接管过副屏，页面可能已变化。动作没有执行：看清现在的画面再继续")
            }
            VScreenDisplayHealth.PreActionBlock.NONE -> Unit
        }
        if (!isRead) GroupEvidence.requireIsolated(d)
        val route = if (!isRead && (describe.startsWith("act:") || freshPage)) ScreenBoundary(d, sid) else null
        route?.check(needTarget = !freshPage)
        if (!strictReadOnly) {
            try {
                if (isRead) VScreenAwake.ensure(d)?.let { _state.update { st -> st.copy(note = it) } }
                else VScreenAwake.ensureForAction(d)?.let { _state.update { st -> st.copy(note = it) } }
            } catch (e: VScreenAwake.ActionBlocked) {
                throw ActionError("DISPLAY_NOT_AWAKE", e.message ?: "副屏未唤醒，未执行请求的触摸、输入或业务按键动作；门禁内部可能已发送定向唤醒")
            }
            if (!isRead) actionStarted[d.displayId] = startedMs
        }
        if (!strictReadOnly && d.shellOwned) runCatching { VScreenRemoteDisplay.touch(d.displayId) }
        if (!strictReadOnly) runCatching { ensureUpright(d) }.onFailure { AppLogger.warning(TAG, "orientation check failed: ${it.message}") }
        // Do not refocus a cached main task: the user may have switched apps.
        _state.update { it.copy(operating = true, action = describe.take(24)) }
        val tStart = SystemClock.elapsedRealtime()
        try {
            route?.check(needTarget = !freshPage)
            val result = block(d)
            // Report focus transfer without touching the main display.
            route?.check()
            // A read, or an action that starts a new page (launch), leaves nothing stale to re-read.
            if ((isRead && !strictReadOnly) || freshPage) { task.rereadRequired = false; task.rereadReason = null }
            logAction(LogEntry(System.currentTimeMillis(), sid, d.generation, describe, true, null, null, null,
                SystemClock.elapsedRealtime() - tStart, isRead), d.displayId, startedMs)
            return result
        } catch (e: ActionError) {
            if (route != null) task.rereadRequired = true
            logAction(LogEntry(System.currentTimeMillis(), sid, d.generation, describe, false, e.code, null, e.message?.take(200),
                SystemClock.elapsedRealtime() - tStart, isRead), d.displayId, startedMs)
            throw e
        } finally {
            Handler(Looper.getMainLooper()).postDelayed({ _state.update { it.copy(operating = false) } }, 600)
        }
    }

    /** v27: the agent was handed the current page with a REREAD/HOST_RESTARTED error: that counts as the re-read. */
    fun acknowledgeReread(sessionId: String) = synchronized(lock) {
        tasks[sessionId]?.let { it.rereadRequired = false; it.rereadReason = null }
    }

    /** Times the guard gave the system focus back to the main screen (status: ime_guard). */
    @Volatile var focusRestores = 0
    @Volatile var focusRestoreFailures = 0

    private fun waitWhileTakenOver(sessionId: String) {
        // v27: 15 s, not 10 min: a held tool call blocks the whole turn (android-vdisplay answers 423 at once).
        val deadline = SystemClock.elapsedRealtime() + 15_000L
        var waited = false
        while (_state.value.takeoverSessionId == sessionId) {
            waited = true
            if (SystemClock.elapsedRealtime() > deadline) {
                throw ActionError("USER_TAKEOVER", "用户正在接管副屏（已等 15 秒）。动作没有执行：停下来告诉用户，等用户点“交还”或告诉你继续，再重发；不要反复重试")
            }
            Thread.sleep(300)
        }
        if (waited) {
            throw ActionError("REREAD_REQUIRED", "用户已交还副屏。页面可能已变化：这次没有执行，先 act（不带步骤）看一眼再继续。")
        }
    }

    // ── helpers used by the command ───────────────────────────────────────

    fun nodeRoots(displayId: Int): List<AccessibilityNodeInfo> =
        VScreenAccessibilityService.getInstance()?.rootNodesForDisplay(displayId) ?: emptyList()


    /** Visible texts / descriptions of [displayId]'s accessibility tree, or null when the service sees nothing there. */
    fun a11yTexts(displayId: Int, max: Int = 400): List<String>? {
        val roots = nodeRoots(displayId)
        if (roots.isEmpty()) return null
        val out = ArrayList<String>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || out.size >= max) return
            if (n.isVisibleToUser) {
                (n.text ?: n.contentDescription)?.toString()?.replace('\n', ' ')?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it.take(120) }
            }
            for (i in 0 until n.childCount) walk(runCatching { n.getChild(i) }.getOrNull(), depth + 1)
        }
        roots.forEach { walk(it, 0) }
        return out
    }

    /**
     * Type [text] into the focused field of [displayId]: accessibility
     * SET_TEXT first (works for Chinese), ASCII `input text` second,
     * clipboard + PASTE key last. Returns the method used.
     */
    @Throws(ActionError::class)
    fun typeText(displayId: Int, text: String, append: Boolean): String {
        GroupEvidence.requireId(displayId)
        val svc = VScreenAccessibilityService.getInstance()
        if (svc != null) {
            val focused = nodeRoots(displayId).firstNotNullOfOrNull {
                runCatching { it.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            }
            if (focused != null && focused.isEditable) {
                val value = if (append) (focused.text?.toString().orEmpty() + text) else text
                if (svc.setNodeText(focused, value)) return "accessibility SET_TEXT"
            }
        }
        if (text.all { it.code in 32..126 }) {
            val r = VScreenShell.asciiText(displayId, text)
            if (r.ok) return "input text"
            throw ActionError(r.code, r.message)
        }
        pasteText(displayId, text)
        return "clipboard paste（无障碍未找到焦点输入框，已用剪贴板粘贴；请读屏核对）"
    }

    /**
     * The field typing goes into. findFocus(FOCUS_INPUT) first; Flutter and some WebViews do not report input focus,
     * so then a focused editable node, then the only visible editable node on the screen.
     */
    /**
     * The field typing goes to: the editable that has input focus. v0.5: an editable that merely exists (a browser's
     * address bar while the page's own field is invisible to accessibility) is NOT it — writing there typed into the
     * address bar while the tool said "typed". When the caller tapped at [at], an editable under that point counts too
     * (some toolkits report focus late or never).
     */
    private fun focusedEditable(displayId: Int, at: Pair<Int, Int>? = null): AccessibilityNodeInfo? {
        val roots = nodeRoots(displayId)
        roots.firstNotNullOfOrNull { runCatching { it.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull() }
            ?.takeIf { it.isEditable }?.let { return it }
        val edits = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 50 || edits.size > 16) return
            if (n.isVisibleToUser && n.isEditable) edits += n
            for (i in 0 until n.childCount) walk(runCatching { n.getChild(i) }.getOrNull(), depth + 1)
        }
        roots.forEach { walk(it, 0) }
        edits.firstOrNull { it.isFocused }?.let { return it }
        if (at != null) return edits.filter { e -> Rect().also { e.getBoundsInScreen(it) }.let { r -> r.contains(at.first, at.second) } }
            .minByOrNull { e -> Rect().also { e.getBoundsInScreen(it) }.let { r -> r.width().toLong() * r.height() } }
        return null
    }

    private fun fieldText(n: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && n.isShowingHintText) return ""
        return n.text?.toString().orEmpty()
    }

    /**
     * v49: type [text] into the field that has input focus and say what happened, without a verdict: the method used
     * and what the field reads afterwards (null when no field could be read; a password field gives its length only).
     * The typed text is never logged.
     */
    /** What typing did: the method, the field it went to (bounds, id) and what that field reads afterwards. */
    /** [checked] false = accessibility could not look at the screen, so [field] null says nothing about focus. */
    class TypeFact(val method: String, val field: String?, val bounds: Rect?, val fieldId: String?, val checked: Boolean = true)

    /** The field that has input focus now, as "id@l,t,r,b" (null: none / not visible to accessibility). */
    fun focusedFieldKey(displayId: Int): String? = runCatching {
        focusedEditable(displayId)?.let { n -> val b = Rect().also { n.getBoundsInScreen(it) }; "${n.viewIdResourceName}@${b.left},${b.top},${b.right},${b.bottom}" }
    }.getOrNull()

    /**
     * Type into the focused field. [tappedAt] / [focusBefore]: where the agent just tapped and which field had focus
     * before that tap. When the focused field is still the one from before the tap and is not where the tap went, the
     * tap did not move focus (it hit something that is not a field): nothing is typed and the error says where focus is.
     * A tap that opened another page whose field is elsewhere (a search bar that opens a search page) moved focus, so it
     * types normally.
     */
    @Throws(ActionError::class)
    fun typeFact(displayId: Int, text: String, append: Boolean, tappedAt: Pair<Int, Int>? = null, focusBefore: String? = null): TypeFact {
        GroupEvidence.requireId(displayId)
        val svc = VScreenAccessibilityService.getInstance()
        val roots = if (svc != null) nodeRoots(displayId) else emptyList()
        val a11y = svc != null && roots.isNotEmpty()
        // Focus can land a moment after the tap (Flutter): look twice.
        val node = if (a11y) focusedEditable(displayId, tappedAt) ?: run { Thread.sleep(300); focusedEditable(displayId, tappedAt) } else null
        val nb = node?.let { n -> Rect().also { n.getBoundsInScreen(it) } }
        val nid = node?.viewIdResourceName?.substringAfterLast('/')
        // v0.5: the field with focus is not where the agent just tapped (a page's own box that accessibility cannot
        // see, while the address bar keeps focus): typing would land in the wrong place. Do not type; say where focus is.
        if (tappedAt != null && nb != null && focusBefore != null && focusBefore == "${node.viewIdResourceName}@${nb.left},${nb.top},${nb.right},${nb.bottom}") {
            val slack = Rect(nb).apply { inset(-24, -24) }
            if (!slack.contains(tappedAt.first, tappedAt.second)) throw ActionError("FOCUS_ELSEWHERE",
                "没有输入：有焦点的输入框在 [${nb.left},${nb.top},${nb.right},${nb.bottom}]" + (nid?.let { "（$it）" } ?: "") +
                    "，不是你刚点的 (${tappedAt.first},${tappedAt.second})。你点的地方可能不是输入框（网页格子、画布），或者它没拿到焦点：" +
                    "看【现在】里哪个元素是“可输入”，或换一种操作（如点屏幕上的数字键）")
        }
        val before = node?.let { fieldText(it) }.orEmpty()
        val method = when {
            node != null && svc!!.setNodeText(node, if (append) before + text else text) -> "无障碍写入"
            text.all { it.code in 32..126 } -> {
                val r = VScreenShell.asciiText(displayId, text)
                if (!r.ok) throw ActionError(r.code, r.message)
                "input text"
            }
            else -> { pasteText(displayId, text); "剪贴板粘贴" }
        }
        if (!a11y) return TypeFact(method, null, null, null, checked = false)
        Thread.sleep(250)
        val after = focusedEditable(displayId, tappedAt) ?: node
        runCatching { after?.refresh() }
        val now = after?.let { if (it.isPassword) "（密码框，${fieldText(it).length} 个字符）" else fieldText(it) }
        val ab = after?.let { n -> Rect().also { n.getBoundsInScreen(it) } }
        return TypeFact(method, now, ab, after?.viewIdResourceName?.substringAfterLast('/'))
    }

    /** Put [text] on the clipboard and press PASTE on [displayId]'s focused field. */
    @Throws(ActionError::class)
    fun pasteText(displayId: Int, text: String): String {
        // Writing the clipboard is allowed from the background; reading it usually is not
        // (Android 10+), so the user's previous clip can be put back only when we could read it.
        val cm = ctx().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        var previous: ClipData? = null
        val latch = CountDownLatch(1)
        var clipOk = false
        Handler(Looper.getMainLooper()).post {
            previous = runCatching { cm.primaryClip }.getOrNull()
            clipOk = runCatching { cm.setPrimaryClip(ClipData.newPlainText("minis-vscreen", text)) }.isSuccess
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        if (!clipOk) throw ActionError("TYPE_FAILED", "无法写入剪贴板")
        val r = VScreenShell.key(displayId, "paste")
        if (!r.ok) throw ActionError(r.code, r.message)
        // Give the app a moment to read the clip, then do not leave our text on the clipboard.
        Thread.sleep(400)
        val restore = CountDownLatch(1)
        var how = "unchanged"
        Handler(Looper.getMainLooper()).post {
            how = runCatching {
                val prev = previous
                if (prev != null) { cm.setPrimaryClip(prev); "restored" }
                else if (Build.VERSION.SDK_INT >= 28) { cm.clearPrimaryClip(); "cleared" }
                else "unchanged"
            }.getOrDefault("unchanged")
            restore.countDown()
        }
        restore.await(2, TimeUnit.SECONDS)
        return "clipboard paste（剪贴板：${when (how) { "restored" -> "已恢复原内容"; "cleared" -> "已清空（系统不让后台读取原内容，无法恢复）"; else -> "未能清理" }}）"
    }

    private fun mainScreenMetrics(context: Context): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            Triple(b.width(), b.height(), context.resources.configuration.densityDpi)
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
            Triple(m.widthPixels, m.heightPixels, m.densityDpi)
        }
    }

    fun Privilege.label(): String = when (this) {
        Privilege.NOT_INSTALLED -> "未安装"
        Privilege.NOT_RUNNING -> "服务未启动"
        Privilege.NOT_AUTHORIZED -> "未授权"
        Privilege.READY -> "已连接且已授权"
    }

    /** The live screen for the preview of [sessionId], or null. */
    fun previewDisplayFor(sessionId: String): VScreenDisplay? {
        val s = _state.value
        if (s.ownerSessionId != sessionId) return null
        return display?.takeIf { !it.released }
    }

    // ── floating window placement (remembered across chats) ───────────────

    // Stored values are validated on the way in AND out: a NaN that an older build saved
    // would otherwise crash the chat (Float.roundToInt) the moment the next window appears.
    private fun prefFloat(key: String, def: Float, min: Float, max: Float): Float {
        if (!::prefs.isInitialized) return def
        val v = runCatching { prefs.getFloat(key, def) }.getOrDefault(def)
        return if (v.isFinite() && v in min..max) v else def
    }
    fun windowScale(): Float = prefFloat(K_WIN_SCALE, 1f, 0.3f, 4f)
    fun windowOnRight(): Boolean = if (::prefs.isInitialized) runCatching { prefs.getBoolean(K_WIN_RIGHT, true) }.getOrDefault(true) else true
    fun windowYFraction(): Float = prefFloat(K_WIN_Y, 0.02f, 0f, 1f)
    fun saveWindow(scale: Float, onRight: Boolean, yFraction: Float) {
        if (!::prefs.isInitialized) return
        val e = prefs.edit().putBoolean(K_WIN_RIGHT, onRight)
        if (scale.isFinite() && scale in 0.3f..4f) e.putFloat(K_WIN_SCALE, scale)
        if (yFraction.isFinite() && yFraction in 0f..1f) e.putFloat(K_WIN_Y, yFraction)
        e.apply()
    }

    /** True while a task of [sessionId] is running (a chat turn is streaming). */
    fun isTaskActive(sessionId: String?): Boolean = sessionId != null && synchronized(lock) { tasks.containsKey(sessionId) }

    /** Latest preview frame without creating anything (查看状态或小窗不会重建). */
    fun latestFrame(sessionId: String): Bitmap? = previewDisplayFor(sessionId)?.latestFrame()
}

internal object LauncherInventory {
    fun entries(pm: android.content.pm.PackageManager) = pm.queryIntentActivities(
        android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER), 0)
}
