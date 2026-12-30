package com.kilon.agentvscreen.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.kilon.agentvscreen.core.BackgroundOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Human-only controls for creating and managing ATVSX's own manual display. */
@Composable
internal fun ManualDisplayControls(
    activity: ComponentActivity,
    compact: Boolean = false,
    switchOnly: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by BackgroundOperation.state.collectAsState()
    val manualOwn = BackgroundOperation.manuallyOpened()
    val hasDisplay = state.displayId != null
    val available = state.idle && !manualOwn && state.takeoverSessionId == null && !state.userStopped && BackgroundOperation.holding() == 0 && !BackgroundOperation.isTaskActive(state.ownerSessionId)
    val aiOwnedDisplay = hasDisplay && !manualOwn
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var chooserOpen by remember { mutableStateOf(false) }
    var approveWork by remember { mutableStateOf<LaunchableApp?>(null) }
    var confirmClose by remember { mutableStateOf(false) }
    var apps by remember { mutableStateOf<List<LaunchableApp>>(emptyList()) }
    var loadingApps by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }

    fun showError(t: Throwable) {
        if (t is CancellationException) throw t
        error = t.message?.takeIf { it.isNotBlank() } ?: "操作失败，请稍后重试"
    }

    fun <T> runIo(action: () -> T, success: ((T) -> Unit)? = null) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { action() }
                busy = false
                success?.invoke(result)
            } catch (t: Throwable) {
                busy = false
                showError(t)
            }
        }
    }

    var pickerTarget by remember { mutableStateOf<Pair<Int?, Long>?>(null) }

    fun loadApps() {
        if (loadingApps || busy) return
        pickerTarget = state.displayId to state.generation
        loadingApps = true
        error = null
        scope.launch {
            try {
                apps = withContext(Dispatchers.IO) { queryLaunchableApps(context) }
                chooserOpen = true
            } catch (t: Throwable) {
                showError(t)
            } finally {
                loadingApps = false
            }
        }
    }

    fun launch(app: LaunchableApp) {
        val target = pickerTarget ?: return
        runIo(
            action = { BackgroundOperation.launchManualApp(app.packageName, target.first, target.second) },
            success = { message: String -> chooserOpen = false; Toast.makeText(context, message, Toast.LENGTH_LONG).show() },
        )
    }

    fun closeManualDisplay() {
        runIo(
            action = { BackgroundOperation.closeManualDisplay() },
            success = { _: Unit -> Toast.makeText(context, "手动副屏已关闭", Toast.LENGTH_SHORT).show() },
        )
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
    ) {
        when {
            switchOnly -> {
                val canSwitch = com.kilon.agentvscreen.core.ManualDisplayPolicy.maySwitch(manualOwn, state.ownerSessionId, state.takeoverSessionId)
                TextButton(onClick = {
                    if (canSwitch) loadApps() else Toast.makeText(context, "先点接管，再换应用", Toast.LENGTH_SHORT).show()
                }, enabled = !busy && !loadingApps && hasDisplay) { Text("换应用") }
            }
            aiOwnedDisplay -> {
                Text(
                    when {
                        state.userStopped -> "AI 已停止。允许继续与交接是不同操作。"
                        available -> "已让出 · 保留当前页面，等待会话接手。"
                        state.takeoverSessionId != null -> "你正在接管，请先在全屏内交还。"
                        else -> "全屏查看不会打断当前 AI。"
                    },
                    fontSize = if (compact) MaterialTheme.typography.bodySmall.fontSize else MaterialTheme.typography.bodyMedium.fontSize,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { runIo(action = { BackgroundOperation.openManualDisplay() }, success = { _: Int -> activity.startActivity(Intent(activity, FullscreenActivity::class.java)) }) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("全屏查看当前副屏") }
            }
            else -> {
                if (!hasDisplay) {
                    Button(
                        onClick = ::loadApps,
                        enabled = !busy && !loadingApps,
                        modifier = Modifier.fillMaxWidth(),
                    ) { ButtonLabel(when {
                        loadingApps -> "加载应用…"
                        busy -> "正在打开副屏…"
                        else -> "选应用打开副屏"
                    }, busy || loadingApps) }
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = ::loadApps, enabled = !busy && !loadingApps, modifier = Modifier.weight(1f)) {
                            ButtonLabel(if (loadingApps) "加载应用…" else "选应用", loadingApps)
                        }
                        OutlinedButton(
                            onClick = { runIo(action = { BackgroundOperation.openManualDisplay() }, success = { _: Int -> activity.startActivity(Intent(activity, FullscreenActivity::class.java)) }) },
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { Text("全屏查看") }
                    }
                    if (manualOwn) {
                        TextButton(onClick = { runIo(action = { BackgroundOperation.yieldManualDisplay(state) }, success = { _: Unit -> Toast.makeText(context, "已让出，下一位 AI 请发送 claim；停止状态不变", Toast.LENGTH_SHORT).show() }) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Text("保留页面并交给 AI")
                        }
                        OutlinedButton(
                            onClick = { confirmClose = true },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("关闭手动副屏") }
                    }
                }
            }
        }
        if (!switchOnly && !chooserOpen) error?.let { AtvsxLogDetails("副屏操作失败", it) }
    }

    if (chooserOpen) {
        val filtered = apps.filter {
            search.isBlank() || it.label.contains(search, ignoreCase = true) || it.packageName.contains(search, ignoreCase = true)
        }
        AlertDialog(
            onDismissRequest = { chooserOpen = false },
            title = { Text("选择副屏应用") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    error?.let { AtvsxLogDetails("打开应用失败", it) }
                    OutlinedTextField(
                        value = search,
                        onValueChange = { search = it },
                        singleLine = true,
                        label = { Text("搜索应用名或包名") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (filtered.isEmpty()) {
                        Text("没有匹配的可启动应用", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                            items(filtered, key = { it.packageName }) { app ->
                                if (!hasDisplay && search.isNotBlank()) {
                                    TextButton(onClick = { approveWork = app }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                        Text("授权亮屏操作 · ${app.label}")
                                    }
                                }
                                if (manualOwn && pickerTarget?.first != null && com.kilon.agentvscreen.core.LitPolicy.matches(app.packageName)) {
                                    TextButton(onClick = {
                                        val target = pickerTarget
                                        val id = target?.first
                                        if (target != null && id != null) runIo(
                                            action = { BackgroundOperation.litPicker(app.packageName, id, target.second) },
                                            success = { msg: String -> chooserOpen = false; Toast.makeText(context, msg, Toast.LENGTH_LONG).show() })
                                    }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                        Text("亮屏试开 ${app.label} · 仅空副屏，不唤醒")
                                    }
                                }
                                TextButton(onClick = { launch(app) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.fillMaxWidth()) {
                                        Text(app.label, maxLines = 1)
                                        Text(app.packageName, maxLines = 1, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { chooserOpen = false }) { Text("取消") } },
        )
    }

    approveWork?.let { chosen ->
        AlertDialog(onDismissRequest = { approveWork = null }, title = { Text("允许下一次亮屏操作？") },
            text = { Text("${chosen.label}\n${chosen.packageName}\n仅在你信任当前 AI 连接时允许。两分钟内首个匹配会话可启动此应用一次，随后两分钟可点击控件、滚动、填写搜索框。搜索可能即时联网。停止可撤销。") },
            dismissButton = { TextButton(onClick = { approveWork = null }) { Text("取消") } },
            confirmButton = { TextButton(enabled = !hasDisplay && !state.userStopped, onClick = {
                runCatching { BackgroundOperation.allowNextWork(chosen.packageName) }.onSuccess { chooserOpen = false; Toast.makeText(context,"已授权下一次亮屏操作",Toast.LENGTH_LONG).show() }.onFailure { showError(it) }
                approveWork = null
            }) { Text("仅允许一次") } })
    }
    if (confirmClose) {
        AlertDialog(
            onDismissRequest = { confirmClose = false },
            title = { Text("关闭手动副屏？") },
            text = { Text("只关闭副屏生命周期，不卸载应用，也不强制停止应用。当前手动页面将不再保留。") },
            dismissButton = { TextButton(onClick = { confirmClose = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = { confirmClose = false; closeManualDisplay() }) { Text("确认关闭") }
            },
        )
    }
}

@Composable
internal fun AtvsxLogDetails(summary: String, details: String) {
    // Retry counters may change while the user is reading the same incident.
    var expanded by remember(summary) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        TextButton(onClick = { expanded = !expanded }) {
            Text(summary + if (expanded) " · 收起详情" else " · 展开详情")
        }
        if (expanded) {
            SelectionContainer {
                Text(details, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp).verticalScroll(rememberScrollState()))
            }
        }
    }
}

private data class LaunchableApp(val label: String, val packageName: String)

private fun queryLaunchableApps(context: Context): List<LaunchableApp> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return context.packageManager.queryIntentActivities(intent, 0)
        .asSequence()
        .mapNotNull { info ->
            val activity = info.activityInfo ?: return@mapNotNull null
            val pkg = activity.packageName
            if (pkg == context.packageName || pkg == "android" || pkg == "com.android.systemui" ||
                pkg.contains("resolver", true) || activity.name.contains("resolver", true)) return@mapNotNull null
            val label = info.loadLabel(context.packageManager)?.toString()?.trim().orEmpty().ifBlank { pkg }
            LaunchableApp(label, pkg)
        }
        .distinctBy { it.packageName }
        .sortedWith(compareBy<LaunchableApp> { it.label.lowercase(java.util.Locale.ROOT) }.thenBy { it.packageName })
        .toList()
}

@Composable
private fun ButtonLabel(text: String, busy: Boolean) {
    if (busy) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
            Text(text)
        }
    } else Text(text)
}
