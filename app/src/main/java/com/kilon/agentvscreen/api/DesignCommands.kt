package com.kilon.agentvscreen.api

import com.kilon.agentvscreen.cmd.NativeOffloadResult
import org.json.JSONException
import org.json.JSONObject

internal const val DESIGN_HELP = """
设计稿（固定副屏截图＋批注，只生成反馈回执，不操作副屏）：
  design-capture
  design-submit <单个 JSON 参数>
  design-review <designId> <revisionId> <reviewKey>
先 design-capture 读取自有副屏布局并锁定底图（MCP 同时附图）；只用本次返回的 captureId、原始宽高和原坐标，不用压缩附图的像素坐标。双框稿使用 schemaVersion=2；旧格式仅定位，不能混用字段。黄实线是原位，蓝虚线是拟改，拟改只作示意。
示例：design-submit '{"schemaVersion":2,"captureId":"替换为实际ID","requestId":"demo-v2","title":"设置页","width":360,"height":640,"regions":[{"id":"title","label":"标题","originalRect":{"x":20,"y":20,"width":320,"height":60},"proposedRect":{"x":20,"y":32,"width":300,"height":60,"cornerRadius":8},"summary":"标题下移并缩窄","description":"避开状态栏，保留右侧留白。"}]}'
两框均须在原图内；圆角只用于拟改框，单位是原图像素。点列表、任一框或批注卡都选择同一项；窄屏批注在图下，长文可展开。
HTTP 客户端也可把同一 JSON 对象 POST 到已认证的 /v1/designs。
新版在提交对象加 designId、parentRevisionId、reviewKey；parentRevisionId 必须是最新版本。
在同一会话查询反馈；reviewKey 不公开。用户在 ATVSX 主屏首页「设计稿」提交反馈。PENDING 不是同意。
不接收外部图片、地址、文件或脚本。旧帧或采集中换帧会短时重试；支持时只对本会话的自有副屏按需取帧；仍无法对齐时不发稿，查看 reason 后重新采集稳定页面。底图引用约5分钟有效，最近4次可提交，已提交稿保留自己的底图。每个设计最多 5 版，最多 10 个设计；应用进程退出后清空。
"""

internal fun designCommand(argv:List<String>, session:String): NativeOffloadResult {
    fun error(code:String, message:String, reason:String? = null) = NativeOffloadResult(2,JSONObject().put("ok",false).put("code",code).put("error",message).apply { if (reason != null) put("reason",reason) }.toString())
    val value = try {
        when (argv.firstOrNull()) {
            "design-capture" -> { require(argv.size == 1); DesignCapture.capture(session) }
            "design-submit" -> { require(argv.size == 2); DesignInbox.submit(session,argv[1]) }
            "design-review" -> {
                require(argv.size == 4 && argv.drop(1).all { it.length in 1..80 })
                DesignInbox.review(session,argv[1],argv[2],argv[3]) ?: return error("DESIGN_NOT_FOUND","设计版本或回执凭据不匹配")
            }
            else -> return error("INVALID_DESIGN","请查看 help design")
        }
    } catch (e: com.kilon.agentvscreen.core.BackgroundOperation.ActionError) {
        return error(e.code,"无法锁定自有副屏截图，请检查副屏状态后重新采集")
    } catch (e: DesignCaptureUnavailable) {
        return error("DESIGN_CAPTURE_UNAVAILABLE","底图缺失、过期、不属于本会话或无法对齐；请在稳定的自有副屏重新 design-capture", e.reason)
    } catch (_: JSONException) {
        return error("INVALID_DESIGN","设计 JSON 不符合约定，请查看 help design")
    } catch (_: IllegalArgumentException) {
        return error("INVALID_DESIGN","参数、版本或容量校验未通过，请查看 help design")
    }
    return NativeOffloadResult(0,value.toString())
}
