package com.kilon.agentvscreen.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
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
internal fun RenderStudioCard(active: Boolean) {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var confirmRelease by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf("单页 HTML · 仅打开可信内容") }
    var image by remember { mutableStateOf(RenderStudio.latest) }
    LaunchedEffect(active) {
        if (active) image = RenderStudio.latest
    }
    fun submit(zip: (() -> ByteArray)?=null, input: () -> List<String>) {
        if (busy) return
        busy=true;state="正在生成预览…"
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) { val a=input()
                    if(zip!=null) RenderStudio.execute(ctx,"/local",a,zip())
                    else RenderStudio.execute(ctx,"/local",a) }
                image=RenderStudio.latest
                state=when(res.text){
                    "RENDER_OWNED" -> "AI 正在使用工作台，可查看最新画面或先释放。"
                    "RENDER_IDLE" -> "尚未打开页面"
                    else -> res.text
                }
            } catch (_: Exception) {state="无法读取，请选用 6 MiB 内的 HTML 或工程 ZIP。"} finally {busy=false}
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
    val zipPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) submit(zip={
            val bytes=ByteArrayOutputStream();val buf=ByteArray(16384)
            requireNotNull(ctx.contentResolver.openInputStream(uri)).use { stream ->
                while(true){val n=stream.read(buf);if(n<0)break;require(bytes.size()+n<=RenderPolicy.LIMIT);bytes.write(buf,0,n)}
            }
            bytes.toByteArray()
        }) { listOf("open","zip") }
    }
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < 0.4f
    val accent = if (dark) Color(0xFF76E5CD) else colors.primary
    val onAccent = if (dark) Color(0xFF00382F) else colors.onPrimary
    val gap = Arrangement.spacedBy(8.dp)
    val inset = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
    Surface(Modifier.fillMaxWidth(), color = colors.background) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("本地预览", style = MaterialTheme.typography.headlineSmall)
            Text("HTML、工程 ZIP 与 AI 快照 · 独立于副屏",
                style = MaterialTheme.typography.bodyMedium)
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), color = colors.surfaceContainer) {
                Box(Modifier.fillMaxWidth().heightIn(min = 210.dp).padding(8.dp), contentAlignment = Alignment.Center) {
                    val frame = image
                    if (frame != null) {
                        Image(frame.asImageBitmap(), "网页预览截图，非交互页面",
                            Modifier.fillMaxWidth().heightIn(max = 420.dp), contentScale = ContentScale.Fit)
                    } else if (!busy) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = gap) {
                            Text("〈 / 〉", style = MaterialTheme.typography.headlineMedium, color = accent)
                            Text("选取文件或试用示例", color = colors.onSurfaceVariant)
                        }
                    }
                    if (busy) CircularProgressIndicator(color = accent)
                }
            }
            if (image != null) Text("静态截图 · 不可点击", style = MaterialTheme.typography.labelSmall, color = accent)
            Text(state, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = gap) {
                Button(onClick = { picker.launch(arrayOf("text/html")) }, enabled = !busy,
                    modifier = Modifier.weight(1f), contentPadding = inset,
                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = onAccent)) { Text("单页 HTML") }
                OutlinedButton(onClick = { submit { listOf("demo") } }, enabled = !busy,
                    modifier = Modifier.weight(1f), contentPadding = inset,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = accent)) { Text("示例") }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = gap) {
                OutlinedButton(onClick = { submit { listOf("reload") } }, enabled = !busy,
                    modifier = Modifier.weight(1f), contentPadding = inset,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = accent)) { Text("重新渲染") }
                OutlinedButton(onClick = {
                    image = RenderStudio.latest
                    if (!busy) state = if (image == null) "暂无画面" else "最近一次截图"
                }, modifier = Modifier.weight(1f), contentPadding = inset,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = accent)) { Text("最近画面") }
            }
            OutlinedButton(onClick={zipPicker.launch(arrayOf("application/zip","application/x-zip-compressed"))},enabled=!busy,modifier=Modifier.fillMaxWidth()) {Text("打开工程 ZIP")}
            Text("仅打开可信内容。ZIP 根目录含 index.html，最多 64 个文件，解压后共 ≤ 6 MiB。重新渲染会清除临时样式。", style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant)
            TextButton(onClick = { confirmRelease = true }, enabled = !busy,
                modifier = Modifier.fillMaxWidth(), contentPadding = inset,
                colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) { Text("释放工作台（含 AI 会话）") }
        }
    }
    if (active && confirmRelease) {
        AlertDialog(
            onDismissRequest = { confirmRelease = false },
            title = { Text("释放工作台？") },
            text = { Text("这会关闭当前渲染页面，也会中断正在使用工作台的 AI 会话。") },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    confirmRelease = false
                    RenderStudio.stopLocal()
                    image = null
                    state = "已请求释放"
                }) { Text("确认释放", color = colors.error) }
            },
            dismissButton = { TextButton(onClick = { confirmRelease = false }) { Text("取消") } },
        )
    }
}
