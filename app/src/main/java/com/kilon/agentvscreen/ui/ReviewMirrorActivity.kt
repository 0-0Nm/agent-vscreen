package com.kilon.agentvscreen.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.Display
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.kilon.agentvscreen.api.DesignImage
import com.kilon.agentvscreen.api.DesignInbox
import java.io.ByteArrayOutputStream
import org.json.JSONArray
import org.json.JSONObject

/** Isolated test launcher. No live capture, service, port, or real feedback. */
class ReviewMirrorActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (display?.displayId?.let { it > Display.DEFAULT_DISPLAY } != true) {
            finish()
            return
        }
        enableEdgeToEdge()
        seedFixtures()
        setContent {
            AvsTheme { DesignReviewPanel(onClose = { finish() }, canRespond = { false }) }
        }
    }

    private fun seedFixtures() {
        if (DesignInbox.inbox.value.isNotEmpty()) return
        val first = DesignInbox.submit(owner, payload(1).toString())
        DesignInbox.submit(owner, payload(2)
            .put("designId", first.getString("designId"))
            .put("parentRevisionId", first.getString("revisionId"))
            .put("reviewKey", first.getString("reviewKey")).toString())
    }

    private fun payload(version: Int): JSONObject {
        val bitmap = Bitmap.createBitmap(1080, 2376, Bitmap.Config.ARGB_8888)
        val jpeg = try {
            val c = Canvas(bitmap)
            c.drawColor(if (version == 1) Color.rgb(190, 224, 250) else Color.rgb(236, 219, 249))
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 62f }
            c.drawText("KELAST", 53f, 110f, p)
            c.drawText("${if (version == 1) "HOME" else "PANEL"} · FIXTURE V$version", 195f, 720f, p)
            if (version == 1) {
                c.drawCircle(948f, 79f, 39f, p)
            } else {
                p.color = Color.WHITE
                c.drawRoundRect(657f, 158f, 1027f, 368f, 24f, 24f, p)
                p.color = Color.BLACK
                p.textSize = 40f
                c.drawText("L3Hub", 697f, 282f, p)
            }
            ByteArrayOutputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out))
                out.toByteArray()
            }
        } finally { bitmap.recycle() }
        val regions = if (version == 1) JSONArray()
            .put(region("title", "首页标题", rect(53,37,816,84), rect(53,140,710,84), "标题下移", "TITLE-END"))
            .put(region("settings", "设置齿轮", rect(869,0,158,158), rect(820,0,215,190).put("cornerRadius",45), "扩大并加圆角", "GEAR-END"))
        else JSONArray()
            .put(region("kernel-panel", "内核弹层", rect(657,158,370,210), rect(565,388,462,225).put("cornerRadius",35), "弹层移动并扩大", "PANEL-END"))
            .put(region("kernel-label", "内核文字", rect(697,225,243,76), rect(645,480,250,80), "文字随弹层移动", "LABEL-END"))
        return JSONObject().put("schemaVersion", 2).put("requestId", "mirror-fixture-$version")
            .put("captureId", DesignInbox.retain(owner, DesignImage(1080, 2376, jpeg)))
            .put("title", if (version == 1) "KELAST 首页 · 测试稿" else "KELAST 弹层 · 测试稿")
            .put("width",1080).put("height",2376).put("regions",regions)
    }

    private fun rect(x: Int, y: Int, w: Int, h: Int) = JSONObject()
        .put("x",x).put("y",y).put("width",w).put("height",h)

    private fun region(id: String, label: String, original: JSONObject, proposed: JSONObject,
                       summary: String, end: String) = JSONObject().put("id",id).put("label",label)
        .put("originalRect",original).put("proposedRect",proposed).put("summary",summary)
        .put("description", "隔离副屏测试说明。展开后可看到全部文本；收起不影响底图与两框。切换到另一版本时，应使用该版本自己的固定图和坐标。$end")

    private companion object { const val owner = "review-mirror-local" }
}
