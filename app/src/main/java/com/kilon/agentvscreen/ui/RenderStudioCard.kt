package com.kilon.agentvscreen.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.kilon.agentvscreen.api.RenderPolicy
import com.kilon.agentvscreen.api.RenderStudio
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RenderStudioCard() {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf("单页 HTML · 仅打开可信内容") }
    var image by remember { mutableStateOf(RenderStudio.latest) }
    fun submit(input: () -> List<String>) {
        if (busy) return
        busy=true;state="正在生成预览…"
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) { RenderStudio.execute(ctx,"/local",input()) }
                image=RenderStudio.latest
                state=when(res.text){
                    "RENDER_OWNED" -> "AI 正在使用工作台，可查看最新画面或先释放。"
                    "RENDER_IDLE" -> "尚未打开页面"
                    else -> res.text
                }
            } catch (_: Exception) {state="无法读取，请选用 6 MiB 内的 UTF-8 单文件 HTML。"} finally {busy=false}
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri!=null) submit {
            val html = requireNotNull(ctx.contentResolver.openInputStream(uri)).use { stream ->
                val bytes=ByteArrayOutputStream();val buf=ByteArray(16384)
                while(true){val n=stream.read(buf);if(n<0)break;require(bytes.size()+n<=RenderPolicy.LIMIT);bytes.write(buf,0,n)}
                bytes.toString("UTF-8")
            }
            listOf("open",html)
        }
    }
    Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(22.dp)) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("渲染工作台",style=MaterialTheme.typography.titleMedium)
            Text("预览 HTML 或查看 AI 最近一次渲染，无需启动副屏。",style=MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick={expanded=!expanded;image=RenderStudio.latest}) {Text(if(expanded)"收起工作台" else "打开工作台")}
            if(expanded){
                Text(state,style=MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Button(enabled=!busy,onClick={picker.launch(arrayOf("text/html"))}) { Text("选文件") }
                    TextButton(enabled=!busy,onClick={submit { listOf("demo") }}) { Text("示例") }
                }
                image?.let { Image(it.asImageBitmap(),"网页预览截图，非交互页面",Modifier.fillMaxWidth().heightIn(max=420.dp)) }
                TextButton(onClick={image=RenderStudio.latest;state=if(image==null)"暂无画面" else "最近一次截图 · 不可点击"}) {Text("查看最近画面")}
                TextButton(enabled=!busy,onClick={submit { listOf("reload") }}) {Text("重新渲染本地快照")}
                TextButton(enabled=!busy,onClick={RenderStudio.stopLocal();image=null;state="已请求释放"}) {Text("释放工作台（含 AI 会话）")}
            }
        }
    }
}
