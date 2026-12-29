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
internal fun RenderStudioCard(active: Boolean, canApprove: () -> Boolean) {
    val context=LocalContext.current
    val ctx = context.applicationContext
    val floating by CanvasFloat.showing.collectAsState()
    var floatNote by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    var confirmRelease by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf("单页 HTML · 仅打开可信内容") }
    val preview by RenderStudio.preview.collectAsState()
    val image = preview.image
    LaunchedEffect(preview.revision) { if(preview.revision==0L && !busy) state="等待预览" }
    fun submit(zip: (() -> ByteArray)?=null, input: () -> List<String>) {
        if (busy) return
        busy=true;state="正在生成预览…"
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) { val a=input()
                    if(zip!=null) RenderStudio.execute(ctx,"/local",a,zip())
                    else RenderStudio.execute(ctx,"/local",a) }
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
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text("本地预览",Modifier.weight(1f),style=MaterialTheme.typography.headlineSmall)
                OutlinedButton(onClick={
                    when {
                        !canApprove() -> floatNote="请回到手机主屏操作浮窗"
                        floating -> {CanvasFloat.hide();floatNote="已隐藏，预览和授权不变"}
                        !android.provider.Settings.canDrawOverlays(ctx) -> {
                            floatNote="允许悬浮窗权限后，请返回再点一次。"
                            runCatching { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,android.net.Uri.parse("package:"+ctx.packageName))) }
                        }
                        else -> floatNote=CanvasFloat.show()
                    }
                }){ Text(if(floating) "隐藏浮窗" else "悬浮预览") }
            }
            if(floatNote.isNotBlank()) Text(floatNote,style=MaterialTheme.typography.bodySmall,color=accent)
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
                            TextButton(onClick = { submit { listOf("open", RenderPolicy.MOTION_SAMPLE) } }) { Text("试用动效示例") }
                        }
                    }
                    if (busy) CircularProgressIndicator(color = accent)
                }
            }
            if (image != null) Text(
                if (floating) "此处是快照 · 点浮窗 ▶ 看 10 秒动效，■ 返回快照" else "快照 #${preview.frame} · 开启悬浮预览可查看动效",
                style = MaterialTheme.typography.labelSmall, color = accent)
            if(active && preview.local) {
                preview.request?.let { ticket ->
                    Text("会话 ${ticket.session} 申请调试 · #${ticket.serial}",style=MaterialTheme.typography.titleMedium)
                    Text("允许后 5 分钟内可读取画面、控制台、输入和调整样式。仅在可信环境核对会话名与编号后允许；会话名不是身份认证。", style=MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement=gap) {
                        OutlinedButton(onClick={if(canApprove()) RenderStudio.decide(ticket,false)}){Text("拒绝")}
                        Button(onClick={state=if(canApprove() && RenderStudio.decide(ticket,true)) "已允许本次调试" else "请在主屏确认请求仍有效，并确认 AI 未暂停"}){Text("允许调试")}
                    }
                }
                preview.access?.let { ticket ->
                    Text("调试中 · ${ticket.session}（最多 5 分钟）")
                    OutlinedButton(onClick={if(canApprove()){RenderStudio.revoke(ticket);state="已收回，当前页面保留"}}){Text("收回调试权")}
                }
            }
            Text(if(image!=null && !preview.local && !busy) "AI 预览 · 版本 ${preview.revision}" else state, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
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
                    state = "已请求释放"
                }) { Text("确认释放", color = colors.error) }
            },
            dismissButton = { TextButton(onClick = { confirmRelease = false }) { Text("取消") } },
        )
    }
}
