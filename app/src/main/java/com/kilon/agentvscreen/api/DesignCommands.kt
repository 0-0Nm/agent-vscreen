package com.kilon.agentvscreen.api

import com.kilon.agentvscreen.cmd.NativeOffloadResult
import org.json.JSONException
import org.json.JSONObject

internal const val DESIGN_HELP = """
设计稿（静态线框，只生成反馈回执，不操作副屏）：
  design-submit <单个 JSON 参数>
  design-review <designId> <revisionId> <reviewKey>
示例：design-submit '{"requestId":"demo-v1","title":"设置页","width":360,"height":640,"regions":[{"id":"title","x":20,"y":20,"width":320,"height":60,"label":"标题区域"}]}'
HTTP 客户端也可把同一 JSON 对象 POST 到已认证的 /v1/designs。
新版在提交对象加 designId、parentRevisionId、reviewKey；parentRevisionId 必须是最新版本。
在同一会话查询反馈；reviewKey 不公开。用户在 ATVSX 主屏首页「设计稿」提交反馈。PENDING 不是同意。
不接收图片、地址、文件或脚本。每个设计最多 5 版，最多 10 个设计；应用进程退出后清空。
"""

internal fun designCommand(argv:List<String>, session:String): NativeOffloadResult {
    fun error(code:String, message:String) = NativeOffloadResult(2,JSONObject().put("ok",false).put("code",code).put("error",message).toString())
    val value = try {
        when (argv.firstOrNull()) {
            "design-submit" -> { require(argv.size == 2); DesignInbox.submit(session,argv[1]) }
            "design-review" -> {
                require(argv.size == 4 && argv.drop(1).all { it.length in 1..80 })
                DesignInbox.review(session,argv[1],argv[2],argv[3]) ?: return error("DESIGN_NOT_FOUND","设计版本或回执凭据不匹配")
            }
            else -> return error("INVALID_DESIGN","请查看 help design")
        }
    } catch (_: JSONException) {
        return error("INVALID_DESIGN","设计 JSON 不符合约定，请查看 help design")
    } catch (_: IllegalArgumentException) {
        return error("INVALID_DESIGN","参数、版本或容量校验未通过，请查看 help design")
    }
    return NativeOffloadResult(0,value.toString())
}
