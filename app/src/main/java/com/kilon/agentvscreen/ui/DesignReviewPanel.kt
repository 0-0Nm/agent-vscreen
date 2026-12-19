package com.kilon.agentvscreen.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kilon.agentvscreen.api.DesignDraft
import com.kilon.agentvscreen.api.DesignRect
import com.kilon.agentvscreen.api.DesignRegion
import com.kilon.agentvscreen.api.DesignInbox
import kotlin.math.max
import kotlin.math.min

@Composable
internal fun DesignReviewPanel(initialRevision: String?, onClose: () -> Unit, canRespond: () -> Boolean) {
    BackHandler(onBack = onClose)

    val drafts by DesignInbox.inbox.collectAsState()
    var selectedRevisionId by remember { mutableStateOf(initialRevision) }
    var selectedRegionId by remember { mutableStateOf<String?>(null) }
    var feedbackText by remember { mutableStateOf("") }
    var submitError by remember { mutableStateOf<String?>(null) }

    val selectedDraft = drafts.firstOrNull { it.revisionId == selectedRevisionId }
        ?: drafts.firstOrNull()

    LaunchedEffect(drafts) {
        val current = selectedRevisionId
        if (current == null || drafts.none { it.revisionId == current }) {
            selectedRevisionId = drafts.firstOrNull()?.revisionId
        }
    }

    LaunchedEffect(selectedDraft?.revisionId) {
        val draft = selectedDraft
        selectedRegionId = draft?.feedback?.regionId
        submitError = null
        feedbackText = ""
    }

    fun selectRegion(regionId: String) {
        selectedRegionId = regionId
    }

    fun submit(decision: String) {
        val draft = selectedDraft ?: return
        if (draft.feedback != null || !canRespond()) return
        val accepted = DesignInbox.respond(draft.id, draft.revisionId, decision, selectedRegionId, feedbackText)
        submitError = if (accepted) null else "未提交：此版本已处理或区域已失效"
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("设计稿 · 非真实界面", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(
                        text = if (drafts.isEmpty()) "暂无待评审设计" else "选择一个版本，标注问题后提交决定",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onClose) {
                    Text("×", fontSize = 28.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            if (drafts.isEmpty()) {
                EmptyReviewState()
                return@Surface
            }

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                VersionRail(
                    drafts = drafts,
                    selectedRevisionId = selectedDraft?.revisionId,
                    onSelect = { selectedRevisionId = it },
                    modifier = Modifier.fillMaxWidth(),
                )

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    selectedDraft?.let { draft ->
                        DraftHeader(draft)
                        Text("固定副屏截图 · 点框只选中标注，不操作原应用", style = MaterialTheme.typography.bodySmall)
                        val jpeg = draft.image.jpeg
                        val bitmap = remember(draft.revisionId) { android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }
                        if (bitmap == null) {
                            Text("底图无法读取，请让 AI 在稳定页面重新采集并发稿。", color = MaterialTheme.colorScheme.error)
                            return@let
                        }
                        ReviewCanvas(
                            draft = draft,
                            bitmap = bitmap,
                            selectedRegionId = selectedRegionId,
                            onSelectRegion = ::selectRegion,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(300.dp),
                        )
                        RegionList(
                            draft = draft,
                            selectedRegionId = selectedRegionId,
                            onSelectRegion = ::selectRegion,
                        )
                        TextButton(onClick = { selectedRegionId = null }) { Text("整稿反馈（不指定区域）") }
                        FeedbackEditor(
                            draft = draft,
                            text = feedbackText,
                            onTextChange = { feedbackText = it.take(500) },
                            submitting = false,
                            onDecision = ::submit,
                        )
                        submitError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
    }
}

@Composable
private fun VersionRail(
    drafts: List<DesignDraft>,
    selectedRevisionId: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("版本", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(drafts, key = { it.revisionId }) { draft ->
                    val selected = draft.revisionId == selectedRevisionId
                    Surface(
                        modifier = Modifier
                            .width(138.dp)
                            .clickable { onSelect(draft.revisionId) },
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                        tonalElevation = if (selected) 2.dp else 0.dp,
                    ) {
                        Column(modifier = Modifier.padding(9.dp)) {
                            Text(
                                text = "v${draft.version} · ${draft.title}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = FontWeight.Bold,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = draft.revisionId,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            draft.feedback?.let { feedback ->
                                Text(
                                    text = decisionLabel(feedback.decision),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = decisionColor(feedback.decision),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DraftHeader(draft: DesignDraft) {
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(draft.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(
            text = "${draft.width} × ${draft.height} · v${draft.version}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private val OriginalColor = Color(0xFFFFC400)
private val ProposedColor = Color(0xFF2F8FFF)

@Composable
private fun ReviewCanvas(
    draft: DesignDraft,
    bitmap: android.graphics.Bitmap,
    selectedRegionId: String?,
    onSelectRegion: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expandedRegionId by remember(draft.revisionId) { mutableStateOf<String?>(null) }
    val comparison = draft.schemaVersion == 2
    val density = LocalDensity.current
    val pickRegion by androidx.compose.runtime.rememberUpdatedState(onSelectRegion)
    val selected by androidx.compose.runtime.rememberUpdatedState(selectedRegionId)
    val cardWidth = 144.dp
    val cardHeight = 58.dp
    val cardGap = 6.dp
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(if (comparison) "黄实线：原位 · 蓝虚线：拟改 · 重叠处可重复点选" else "仅定位 · 无拟改框",
            style = MaterialTheme.typography.bodySmall)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val widthPx = with(density) { (maxWidth - 20.dp).toPx().coerceAtLeast(1f) }
            val heightPx = with(density) { 280.dp.toPx() }
            val transform = aspectTransform(widthPx, heightPx, draft.width, draft.height)
            val sideWidthPx = with(density) { cardWidth.toPx() }
            val cardHeightPx = with(density) { cardHeight.toPx() }
            val gapPx = with(density) { cardGap.toPx() }
            val left = draft.regions.filter { r ->
                val frame = r.proposedRect ?: r.originalRect
                frame.x + frame.width / 2f < draft.width / 2f
            }
            val right = draft.regions.filter { it !in left }
            val canUseSides = comparison && density.fontScale <= 1.15f &&
                transform.left >= sideWidthPx + 3 * gapPx &&
                max(left.size, right.size) * (cardHeightPx + gapPx) <= heightPx
            val rails = if (canUseSides) listOf(left, right).map { regions ->
                regions.sortedBy { transform.rect(it.proposedRect ?: it.originalRect).center.y }
                    .mapIndexed { i, region ->
                        val frame = transform.rect(region.proposedRect ?: region.originalRect)
                        val minY = i * (cardHeightPx + gapPx)
                        val maxY = heightPx - cardHeightPx - (regions.size - i - 1) * (cardHeightPx + gapPx)
                        region to (frame.center.y - cardHeightPx / 2).coerceIn(minY, maxY)
                    }.fold(emptyList<Pair<DesignRegion, Float>>()) { acc, (region, y) ->
                        acc + (region to max(y, acc.lastOrNull()?.second?.plus(cardHeightPx + gapPx) ?: 0f))
                    }
            } else emptyList()
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Card(modifier = modifier, colors = CardDefaults.cardColors(containerColor = Color(0xFF111820))) {
                    Box(Modifier.fillMaxSize().padding(10.dp)) {
                        Canvas(Modifier.fillMaxSize().pointerInput(draft.revisionId, transform) {
                            detectTapGestures { point ->
                                val hits = draft.regions.asReversed().filter { region ->
                                    val at = transform.toSource(point)
                                    contains(region.originalRect, at) || region.proposedRect?.let { contains(it, at) } == true
                                }
                                if (hits.isNotEmpty()) {
                                    val current = hits.indexOfFirst { it.id == selected }
                                    pickRegion(hits[(current + 1) % hits.size].id)
                                }
                            }
                        }) {
                            drawContext.canvas.nativeCanvas.drawBitmap(bitmap, null,
                                android.graphics.RectF(transform.left, transform.top,
                                    transform.left + transform.width, transform.top + transform.height),
                                android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                            rails.forEachIndexed { side, entries -> entries.forEach { (region, y) ->
                                val frame = transform.rect(region.proposedRect ?: region.originalRect)
                                val sign = if (side == 0) -1 else 1
                                val edge = if (side == 0) transform.left else transform.left + transform.width
                                val anchor = if (side == 0) frame.left else frame.right
                                val end = if (side == 0) sideWidthPx else widthPx - sideWidthPx
                                val elbow = edge + sign * gapPx
                                val middle = y + cardHeightPx / 2
                                val ink = if (region.id == selectedRegionId) Color.White else Color(0xFF8EA8C7)
                                drawLine(ink, Offset(anchor, frame.center.y), Offset(elbow, frame.center.y), 1.dp.toPx())
                                drawLine(ink, Offset(elbow, frame.center.y), Offset(elbow, middle), 1.dp.toPx())
                                drawLine(ink, Offset(elbow, middle), Offset(end, middle), 1.dp.toPx())
                            } }
                            draft.regions.forEach { region ->
                                drawAnnotationFrame(transform.rect(region.originalRect), OriginalColor,
                                    region.id == selectedRegionId, false, 0f)
                            }
                            draft.regions.forEachIndexed { index, region ->
                                val original = transform.rect(region.originalRect)
                                val proposed = region.proposedRect?.let { r -> transform.rect(r).also {
                                    drawAnnotationFrame(it, ProposedColor, region.id == selectedRegionId, true, r.cornerRadius * transform.scale)
                                } }
                                drawSharedMarker(index + 1, original, proposed, region.id == selectedRegionId)
                            }
                        }
                        rails.forEachIndexed { side, entries -> entries.forEach { (region, y) ->
                            AnnotationCard(region, draft.regions.indexOf(region) + 1, region.id == selectedRegionId,
                                false, { onSelectRegion(region.id); expandedRegionId = region.id }, null,
                                Modifier.align(if (side == 0) Alignment.TopStart else Alignment.TopEnd)
                                    .offset(y = with(density) { y.toDp() }).width(cardWidth).height(cardHeight))
                        } }
                    }
                }
                if (comparison) {
                    val visible = if (canUseSides) draft.regions.filter { it.id == expandedRegionId } else draft.regions
                    visible.forEach { region ->
                        AnnotationCard(region, draft.regions.indexOf(region) + 1, region.id == selectedRegionId,
                            region.id == expandedRegionId, { onSelectRegion(region.id) },
                            { onSelectRegion(region.id); expandedRegionId = if (expandedRegionId == region.id) null else region.id },
                            Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

private fun contains(rect: DesignRect, p: Offset): Boolean =
    p.x >= rect.x && p.x <= rect.x + rect.width && p.y >= rect.y && p.y <= rect.y + rect.height

private fun CanvasTransform.rect(rect: DesignRect): Rect = rect(rect.x, rect.y, rect.width, rect.height)

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawAnnotationFrame(
    rect: Rect, color: Color, selected: Boolean, dashed: Boolean, radius: Float,
) {
    val style = Stroke(
        width = if (selected) 3.dp.toPx() else 1.5.dp.toPx(),
        pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()), 0f) else null,
    )
    drawRoundRect(color = color, topLeft = rect.topLeft, size = rect.size,
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(radius), style = style)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSharedMarker(
    number: Int, original: Rect, proposed: Rect?, selected: Boolean,
) {
    val anchor = proposed ?: original
    val radius = if (selected) 11f else 9f
    drawCircle(if (selected) Color(0xFFFFC400) else Color(0xFF263747), radius, anchor.topLeft + Offset(radius, radius))
    drawContext.canvas.nativeCanvas.drawText(
        number.toString(), anchor.left + radius - 3.5f, anchor.top + radius + 4f,
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.White.toArgb(); textSize = 12f; typeface = android.graphics.Typeface.DEFAULT_BOLD
        },
    )
}

@Composable
private fun AnnotationCard(
    region: DesignRegion,
    number: Int,
    selected: Boolean,
    expanded: Boolean,
    onClick: () -> Unit,
    onExpand: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Surface(modifier = modifier.clickable(onClick = onClick), shape = RoundedCornerShape(8.dp),
        color = if (selected) Color(0xFFFFF2B8) else Color(0xFFEAF3FF),
        tonalElevation = if (selected) 3.dp else 1.dp) {
        Column(Modifier.padding(7.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("$number · ${region.label}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                color = if (selected) Color(0xFF6E5200) else Color(0xFF174C86), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(region.summary ?: "位置与尺寸示意", style = MaterialTheme.typography.labelSmall, maxLines = if (expanded) 4 else 1, overflow = TextOverflow.Ellipsis)
            if (expanded) region.description?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (onExpand != null && region.description?.isNotBlank() == true) TextButton(onClick = onExpand) {
                Text(if (expanded) "收起" else "展开说明", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun RegionList(
    draft: DesignDraft,
    selectedRegionId: String?,
    onSelectRegion: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("标注区域", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        if (draft.regions.isEmpty()) Text("此版本没有可选区域", color = MaterialTheme.colorScheme.onSurfaceVariant)
        else draft.regions.forEachIndexed { index, region ->
            val selected = region.id == selectedRegionId
            Surface(modifier = Modifier.fillMaxWidth().clickable { onSelectRegion(region.id) }, shape = RoundedCornerShape(10.dp),
                color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${index + 1}", fontWeight = FontWeight.Bold, modifier = Modifier.width(28.dp))
                    Column(Modifier.weight(1f)) {
                        Text(region.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (draft.schemaVersion >= 2) Text(region.summary ?: "位置与尺寸示意", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    val original = region.originalRect
                    val proposed = region.proposedRect
                    Text(if (proposed == null) "${original.width}×${original.height}"
                        else if (original == proposed) "位置不变"
                        else "${original.width}×${original.height} → ${proposed.width}×${proposed.height}", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun FeedbackEditor(
    draft: DesignDraft,
    text: String,
    onTextChange: (String) -> Unit,
    submitting: Boolean,
    onDecision: (String) -> Unit,
) {
    val alreadySubmitted = draft.feedback != null
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("反馈", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        if (alreadySubmitted) {
            val feedback = draft.feedback!!
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(decisionLabel(feedback.decision), fontWeight = FontWeight.SemiBold, color = decisionColor(feedback.decision))
                    feedback.regionId?.let { Text("区域：$it", style = MaterialTheme.typography.bodySmall) }
                    if (feedback.text.isNotBlank()) Text(feedback.text, style = MaterialTheme.typography.bodyMedium)
                }
            }
        } else {
            BasicTextField(
                value = text,
                onValueChange = onTextChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(112.dp)
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp))
                    .padding(12.dp),
                textStyle = TextStyle(color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp),
                decorationBox = { inner ->
                    Box {
                        if (text.isEmpty()) Text("写下针对所选区域的反馈（可选）", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                        inner()
                    }
                },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${text.length}/500", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                OutlinedButton(enabled = !submitting, onClick = { onDecision("NEEDS_CHANGES") }) { Text("需要修改") }
                Spacer(Modifier.width(6.dp))
                TextButton(enabled = !submitting, onClick = { onDecision("REJECTED") }) { Text("拒绝") }
                Spacer(Modifier.width(6.dp))
                Button(enabled = !submitting, onClick = { onDecision("DESIGN_APPROVED") }) { Text("通过") }
            }
        }
    }
}

@Composable
private fun EmptyReviewState() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("没有待评审版本", style = MaterialTheme.typography.titleMedium)
            Text("新的设计到达后会显示在这里", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private data class CanvasTransform(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val scale: Float,
) {
    fun rect(x: Int, y: Int, w: Int, h: Int): Rect = Rect(
        left + x * scale,
        top + y * scale,
        left + (x + w) * scale,
        top + (y + h) * scale,
    )

    fun toSource(point: Offset): Offset = Offset((point.x - left) / scale, (point.y - top) / scale)
}

private fun aspectTransform(canvasWidth: Float, canvasHeight: Float, sourceWidth: Int, sourceHeight: Int): CanvasTransform {
    val safeWidth = sourceWidth.coerceAtLeast(1)
    val safeHeight = sourceHeight.coerceAtLeast(1)
    val scale = min(canvasWidth / safeWidth, canvasHeight / safeHeight).coerceAtLeast(0.01f)
    val width = safeWidth * scale
    val height = safeHeight * scale
    return CanvasTransform((canvasWidth - width) / 2f, (canvasHeight - height) / 2f, width, height, scale)
}

private fun decisionLabel(decision: String): String = when (decision) {
    "DESIGN_APPROVED" -> "已通过"
    "NEEDS_CHANGES" -> "需要修改"
    "REJECTED" -> "已拒绝"
    else -> decision
}

@Composable
private fun decisionColor(decision: String): Color = when (decision) {
    "DESIGN_APPROVED" -> Color(0xFF2E9B66)
    "NEEDS_CHANGES" -> Color(0xFFB27600)
    "REJECTED" -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
