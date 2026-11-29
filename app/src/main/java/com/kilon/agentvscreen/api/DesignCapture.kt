package com.kilon.agentvscreen.api

import android.graphics.Bitmap
import com.kilon.agentvscreen.cmd.LayoutInspector
import java.io.ByteArrayOutputStream
import org.json.JSONObject

/** Only use a detached bitmap accepted by the existing scoped, read-only layout collector. */
internal object DesignCapture {
    @Synchronized fun capture(session:String):JSONObject {
        val snapshot = LayoutInspector.capture(session)
        val bitmap = snapshot.bitmap ?: throw DesignCaptureUnavailable()
        try {
            val data = snapshot.data
            val width = data.optInt("width"); val height = data.optInt("height")
            if (!data.optBoolean("available") || !data.optBoolean("boxes_enabled") ||
                data.optString("alignment") != "BEST_EFFORT" || data.optBoolean("screenshot_suppressed",true) ||
                data.optBoolean("contains_password",true) || data.optBoolean("truncated",true) ||
                width !in 100..4096 || height !in 100..4096 ||
                bitmap.width != width || bitmap.height != height) throw DesignCaptureUnavailable()
            val scale = minOf(1f,1280f / maxOf(width,height))
            val small = if (scale == 1f) bitmap else Bitmap.createScaledBitmap(bitmap,
                (width*scale).toInt().coerceAtLeast(1),(height*scale).toInt().coerceAtLeast(1),true)
            try {
                val bytes = ByteArrayOutputStream()
                if (!small.compress(Bitmap.CompressFormat.JPEG,80,bytes) || bytes.size() !in 1..524288)
                    throw DesignCaptureUnavailable()
                val id = DesignInbox.retain(session,DesignImage(width,height,bytes.toByteArray()))
                return JSONObject().put("ok",true).put("captureId",id).put("width",width).put("height",height)
                    .put("targetPackage",data.optString("targetPackage")).put("nodes",data.getJSONArray("nodes"))
                    .put("alignment","BEST_EFFORT").put("read_only",true)
            } finally { if (small !== bitmap) small.recycle() }
        } finally { bitmap.recycle() }
    }
}
