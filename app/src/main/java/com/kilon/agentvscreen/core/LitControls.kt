package com.kilon.agentvscreen.core

import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Window
import com.kilon.agentvscreen.host.VScreenAccessibilityService
import java.text.Normalizer
import java.util.Locale

/** One instance per guarded display session. No gesture, key or active-window fallback. */
@Suppress("DEPRECATION")
internal class LitControls(private val service: VScreenAccessibilityService, private val display: Int,
                           private val pkg: String) {
    private class Command(val action: Int, val arg: String, val result: String)
    private data class Shape(val id: String?, val cls: String?, val hint: String?, val desc: String?,
                             val input: Int, val direct: Boolean)
    private class Pin(val node: Node, val shape: Shape, val value: String)
    private var last: Pin? = null
    var attempted = false
        private set
    @Volatile var stage: String = "IDLE"
        private set
    @Volatile var edgeChanged: Boolean? = null
        private set
    @Volatile var forwardAfter: Boolean? = null
        private set
    private var busy = false

    private val risk = Regex("支付|付款|付钱|购买|下单|结算|充值|转账|转帐|汇款|提现|红包|打赏|订阅|扣款|收款|交易|退款|确认|确定|同意|允许|授权|登录|登陆|注册|密码|验证码|提交|发送|发出|发布|发表|转发|分享|上传|拨打|呼叫|删除|清空|清除|移除|注销|退出|卸载|安装|重置|格式化|保存|完成|继续|下一步|接受|批准|签署|签约|开通|订购|订票|预订|结账|捐款|汇出|立即购|买入|卖出|兑换|销毁|抹掉|解散|封禁|拉黑|清理|購買|轉帳|轉賬|發送|刪除|確認|授權|pay|donate|trade|sell|purchase|buy|checkout|order|transfer|withdraw|subscribe|submit|send|publish|post|forward|share|upload|call|delete|remove|erase|clear|reset|confirm|approve|accept|allow|authorize|login|signin|password|install|save|continue|proceed|done|next|^ok$")
    private fun safe(s: String?) {
        if (s == null) return
        check(s.length <= 512)
        val key = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() }
        check(!risk.containsMatchIn(key))
    }

    private fun parse(body: String): Command {
        check(body.length in 1..512 && body == body.trim() &&
            body.none { it == ';' || it.isISOControl() || it == '\u2028' || it == '\u2029' ||
                Character.getType(it) == Character.FORMAT.toInt() })
        return when {
            body == "scroll up" -> Command(Node.ACTION_SCROLL_BACKWARD, "", "UP")
            body == "scroll down" -> Command(Node.ACTION_SCROLL_FORWARD, "", "DOWN")
            body == "clear" -> Command(Node.ACTION_SET_TEXT, "", "CLEAR")
            body.startsWith("tap ") || body.startsWith("type ") -> {
                val arg = body.substringAfter(' ')
                check(arg.isNotBlank() && arg == arg.trim() && !arg.startsWith("--"))
                safe(arg)
                if (body.startsWith("tap ")) Command(Node.ACTION_CLICK, arg, "TAP")
                else Command(Node.ACTION_SET_TEXT, arg, "TYPE")
            }
            else -> error("COMMAND")
        }
    }

    private fun window(id: Int?): Window {
        LitSearchQa.uninterrupted()
        check(display > 0 && pkg.isNotBlank() && VScreenAccessibilityService.getInstance() === service)
        val w = checkNotNull(service.windowsOnAllDisplays.get(display)?.singleOrNull())
        check(w.type == Window.TYPE_APPLICATION && w.id >= 0 && (id == null || w.id == id))
        if (Build.VERSION.SDK_INT >= 33) check(w.displayId == display)
        return w
    }

    private fun bounds(n: Node) = Rect().also { n.getBoundsInScreen(it) }
    private fun has(n: Node, action: Int) = n.actionList.any { it.id == action }
    private fun field(n: Node) = n.isEditable || n.className?.toString() == "android.widget.EditText" ||
        has(n, Node.ACTION_SET_TEXT)
    private fun matches(n: Node, label: String) = n.text?.toString() == label || n.contentDescription?.toString() == label

    private fun shape(n: Node): Shape {
        val id = n.viewIdResourceName
        val hint = n.hintText?.toString()
        val desc = n.contentDescription?.toString()
        val direct = LitSearchQa.semantic(hint, desc, id?.substringAfterLast('/'), n.inputType)
        return Shape(id, n.className?.toString(), hint, desc, n.inputType, direct)
    }

    private fun search(n: Node, s: Shape, labels: Set<String>, pinned: Boolean) {
        check(n.isEditable && n.isFocused && !n.isMultiLine && !n.isPassword &&
            s.cls == "android.widget.EditText" && has(n, Node.ACTION_SET_TEXT))
        if (s.direct) return
        check(s.input == 0 || s.input and 0x60fff == 1)
        check(s.hint.isNullOrBlank() || s.hint == "搜索")
        check(s.desc.isNullOrBlank() || s.desc == "搜索")
        check(s.id.isNullOrEmpty() || s.id.substringAfterLast('/') in setOf(
            "search", "search_input", "search_src_text", "et_search", "search_edit_text"))
        check(LitNav.tabs(labels) && "关闭" in labels && (pinned || "搜索" in labels || s.hint == "搜索"))
    }

    // A hint counts as empty only when the provider marks it as a hint.
    private fun value(n: Node): String {
        val v = n.text?.toString().orEmpty()
        if (!n.isShowingHintText) return v
        check(v.isNotEmpty() && v == n.hintText?.toString())
        return ""
    }

    private fun large(n: Node, frame: Rect): Boolean {
        val r = bounds(n)
        return r.intersect(frame) && r.width().toLong() * 2 >= frame.width() &&
            r.height().toLong() * 3 >= frame.height()
    }

    private fun list(n: Node): Boolean {
        val cls = n.className?.toString().orEmpty()
        return cls.endsWith("ListView") || cls.endsWith("RecyclerView") || n.collectionInfo != null ||
            matches(n, "聊天列表")
    }

    private class Hit(val node: Node, val shape: Shape, val rect: Rect, val value: String,
                      val frame: Rect, val edges: LitNav.Edges?, val isList: Boolean)
    private fun edges(n: Node) = LitNav.Edges(has(n, Node.ACTION_SCROLL_FORWARD),
        has(n, Node.ACTION_SCROLL_BACKWARD))
    private class Redraw(val reason: String) : IllegalStateException()

    /** Only echo may discard an incomplete tree. Never accept a partial walk. */
    private fun scan(c: Command, id: Int, pin: Pin?, previous: Hit? = null,
                     echoOld: String? = null, beforeRefresh: (() -> Unit)? = null): Hit {
        val reading = echoOld != null
        val scroll = c.action != Node.ACTION_CLICK && c.action != Node.ACTION_SET_TEXT
        val phase = stage
        stage = phase + "_ROOT"
        val root = window(id).root ?: throw Redraw("ROOT_MISSING")
        fun belongs(n: Node) = n.windowId == id && n.packageName?.toString() == pkg
        check(belongs(root))
        val refreshed = root.refresh()
        check(belongs(root))
        if (!refreshed) throw Redraw("ROOT_REFRESH")
        stage = phase + "_TREE"
        val frame = bounds(root)
        check(!frame.isEmpty)
        val candidates = mutableListOf<Node>()
        val labels = mutableSetOf<String>()
        var budget = 1024
        fun walk(n: Node, depth: Int) {
            LitSearchQa.uninterrupted()
            check(depth <= 48 && --budget >= 0 && belongs(n))
            if (n.isVisibleToUser) when (c.action) {
                Node.ACTION_CLICK -> if (matches(n, c.arg)) candidates.add(n)
                Node.ACTION_SET_TEXT -> if (field(n)) {
                    // A later missing child must not hide an already observed conflict.
                    if (reading) {
                        check(pin != null && candidates.isEmpty() && n == pin.node && shape(n) == pin.shape)
                        check(n.isFocused && n.isEnabled && n.isEditable && !n.isPassword &&
                            !n.isMultiLine && has(n, Node.ACTION_SET_TEXT))
                        val current = value(n)
                        check(current == echoOld || current == c.arg)
                    }
                    candidates.add(n)
                } else {
                    for (label in listOf("文件", "链接", "图片", "关闭", "搜索")) {
                        if (matches(n, label)) labels.add(label)
                    }
                }
                else -> if (n.isScrollable && !field(n) && !n.isPassword && large(n, frame) &&
                    (has(n, Node.ACTION_SCROLL_FORWARD) || has(n, Node.ACTION_SCROLL_BACKWARD))) candidates.add(n)
            }
            val count = n.childCount
            check(count in 0..budget)
            for (i in 0 until count) {
                val child = n.getChild(i) ?: throw Redraw("MISSING_CHILD")
                walk(child, depth + 1)
            }
            check(n.childCount == count)
        }
        walk(root, 0)
        // Select the container independently of direction. Never switch at a list edge.
        stage = phase + "_TARGET"
        val lists = if (scroll) candidates.filter(::list) else emptyList()
        val n = checkNotNull((if (lists.isEmpty()) candidates else lists).singleOrNull())
        val s = shape(n)
        val rect = bounds(n)
        check(!rect.isEmpty && Rect.intersects(frame, rect))
        check(previous == null || (n == previous.node && s == previous.shape && rect == previous.rect))
        check(pin == null || (n == pin.node && s == pin.shape))
        if (scroll && previous != null) check(frame == previous.frame && list(n) == previous.isList)
        val initial = if (scroll) edges(n) else null
        // Only a post-scroll observation may lack the requested action at the new edge.
        fun verify(): String {
            check(belongs(n) && n.isVisibleToUser && n.isEnabled && !n.isPassword &&
                ((reading && scroll) || has(n, c.action)))
            when (c.action) {
                Node.ACTION_CLICK -> {
                    check(matches(n, c.arg) && n.isClickable && !field(n))
                    safe(n.text?.toString()); safe(s.desc); safe(s.id?.substringAfterLast('/'))
                    safe(n.actionList.first { it.id == c.action }.label?.toString())
                }
                Node.ACTION_SET_TEXT -> {
                    search(n, s, labels, pin != null)
                    return value(n)
                }
                else -> check(n.isScrollable && !field(n) && large(n, frame) && list(n) == lists.isNotEmpty())
            }
            return ""
        }
        val before = verify()
        if (reading && !scroll) check(before == echoOld || before == c.arg)
        stage = phase + "_REFRESH"
        beforeRefresh?.invoke()
        window(id)
        if (!n.refresh()) throw Redraw("TARGET_REFRESH")
        stage = phase + "_IDENTITY"
        check(belongs(n) && shape(n) == s)
        val refreshedRect = bounds(n)
        // A search clear affordance changes the text field width. Recheck viewport,
        // not exact width, for readback only. Dispatch still needs identical bounds.
        if (reading && !scroll) {
            check(!refreshedRect.isEmpty && Rect.intersects(frame,refreshedRect) && Rect.intersects(rect,refreshedRect))
        } else check(refreshedRect == rect)
        stage = phase + "_VALUE"
        val after = verify()
        // During readback only, a cached old value may advance to the requested value.
        check(after == before || (echoOld != null && before == echoOld && after == c.arg))
        if (scroll) {
            check(edges(n) == initial)
            if (!reading && previous != null) check(initial == previous.edges)
        }
        return Hit(n, s, rect, after, frame, initial, scroll && list(n))
    }

    // One shared read budget for cached values, redraw gaps and edge settlement.
    private fun echo(c: Command, hit: Hit, pin: Pin?, guard: () -> Unit) {
        val start = SystemClock.elapsedRealtime()
        val id = hit.node.windowId
        val phase = c.result + "_READ"
        var pending: LitNav.Edges? = null
        fun checkpoint() {
            guard()
            window(id)
            check(SystemClock.elapsedRealtime() - start in 0L until 1500L)
        }
        stage = phase + "_WAIT"
        Thread.sleep(if (pin != null) 320L else 450L)
        for (i in 0 until 6) {
            checkpoint()
            stage = phase
            val seen = try {
                if (pin != null) {
                    val scope = LitSearchWindow(service,display,pkg)
                    val node = scope.field()
                    check(node == pin.node && node.windowId == id && shape(node) == pin.shape)
                    if (!node.refresh()) throw Redraw("FIELD_REFRESH")
                    check(node.isVisibleToUser && node.isEnabled && node.isFocused && node.isEditable &&
                        !node.isPassword && !node.isMultiLine && node.packageName?.toString() == pkg && shape(node)==pin.shape)
                    check(value(node) == hit.value || value(node) == c.arg)
                }
                scan(c, id, pin, previous = if (pin == null) hit else null, echoOld = hit.value)
            } catch (gap: LitSearchQa.Incomplete) {
                stage = phase + "_" + gap.gap.name
                null
            } catch (gap: Redraw) {
                stage = phase + "_" + gap.reason
                pending = null
                edgeChanged = null
                forwardAfter = null
                null
            }
            checkpoint()
            if (seen != null && pin != null) {
                if (seen.value == c.arg) return
                check(seen.value == hit.value)
                stage = phase + "_OLD"
            } else if (seen != null) {
                val from = checkNotNull(hit.edges)
                val to = checkNotNull(seen.edges)
                val step = if (c.action == Node.ACTION_SCROLL_FORWARD) LitNav.Step.DOWN else LitNav.Step.UP
                val changed = LitNav.edgeChanged(step, from, to)
                check(changed || from == to)
                if (pending == to) {
                    forwardAfter = to.forward
                    edgeChanged = changed
                    if (changed) return
                } else {
                    forwardAfter = null
                    edgeChanged = null
                }
                pending = to
                stage = phase + if (changed) "_SETTLE" else "_UNCHANGED"
            }
            if (i == 5 || SystemClock.elapsedRealtime() - start >= 1420L) break
            Thread.sleep(80L)
        }
        if (pin == null && edgeChanged == false) return
        error("ECHO")
    }

    @Synchronized
    fun perform(body: String, guard: () -> Unit): String {
        check(!busy)
        attempted = false
        edgeChanged = null
        forwardAfter = null
        stage = "PARSE"
        busy = true
        try {
            val c = parse(body)
            stage = c.result + "_PRECHECK"
            val editing = c.action == Node.ACTION_SET_TEXT
            val clearing = editing && c.arg.isEmpty()
            val saved = last
            last = null // consume before any attempt, including failed clear checks
            val pin = if (clearing) checkNotNull(saved) else null
            val old = pin?.value.orEmpty()
            guard()
            val id = window(saved?.node?.windowId).id
            val first = scan(c, id, pin)
            check(first.value == old)
            val args = if (editing) Bundle().apply {
                putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, c.arg)
            } else null
            guard()
            stage = c.result + "_RECHECK"
            val hit = scan(c, id, pin, first, beforeRefresh = guard)
            check(hit.value == old)
            val witness = if (editing) pin ?: Pin(checkNotNull(Node.obtain(hit.node)), hit.shape, c.arg) else null
            window(id)
            try {
                LitSearchQa.uninterrupted()
                stage = c.result + "_DISPATCH"
                attempted = true
                check(hit.node.performAction(c.action, args))
                stage = c.result + "_POSTCHECK"
            } finally {
                guard()
            }
            window(id)
            if (c.action != Node.ACTION_CLICK) echo(c, hit, witness, guard)
            stage = c.result + "_FINAL_GUARD"
            guard()
            last = when {
                editing && !clearing -> witness
                !editing && c.action != Node.ACTION_CLICK -> saved
                else -> null
            }
            stage = c.result + "_DONE"
            return c.result
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            error("INTERRUPTED")
        } catch (_: Exception) {
            error("CONTROL_REJECTED")
        } finally {
            busy = false
        }
    }
}
