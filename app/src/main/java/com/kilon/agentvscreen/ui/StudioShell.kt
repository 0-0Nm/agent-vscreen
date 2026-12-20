package com.kilon.agentvscreen.ui

import androidx.compose.foundation.*
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.*
import com.kilon.agentvscreen.api.DesignDraft
import com.kilon.agentvscreen.core.BackgroundOperation

// Keep exactly one composition per page (including launchers and jobs), but
// only measure and place the selected page. Hidden pages have no input targets.
@Composable internal fun StudioPage(active:Boolean, content:@Composable ColumnScope.()->Unit) {
    val scroll=rememberScrollState()
    Layout(modifier=if(active) Modifier.fillMaxSize() else Modifier.clearAndSetSemantics {}, content={
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal=18.dp,vertical=12.dp),
            verticalArrangement=Arrangement.spacedBy(14.dp),content=content)
    }) { children, constraints ->
        if (!active) layout(0,0) {} else {
            val child=children.single().measure(constraints)
            layout(child.width,child.height) { child.placeRelative(0,0) }
        }
    }
}

@Composable internal fun StudioHeader(page:Int, enabled:Boolean, alive:Boolean, error:Boolean, change:(Boolean)->Unit) {
    val colors=MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(horizontal=18.dp,vertical=6.dp),verticalAlignment=Alignment.CenterVertically) {
        Image(androidx.compose.ui.res.painterResource(com.kilon.agentvscreen.R.drawable.ic_logo),null,Modifier.size(35.dp).clip(RoundedCornerShape(10.dp)))
        Spacer(Modifier.width(10.dp))
        Text(listOf("ATVSX","工作台","审阅","设置")[page],Modifier.weight(1f),fontSize=20.sp,fontWeight=FontWeight.Bold,letterSpacing=1.sp)
        Text(when { !enabled -> "已关闭"; error -> "监听异常"; alive -> "服务在线"; else -> "未运行" },fontSize=12.sp,color=if(!enabled) colors.onSurfaceVariant else if(error || !alive) colors.error else colors.primary)
        Spacer(Modifier.width(8.dp))
        Switch(enabled,change,Modifier.semantics { contentDescription="后台副屏服务" })
    }
}

@Composable internal fun StudioNav(page:Int,pending:Int,select:(Int)->Unit) {
    val colors=MaterialTheme.colorScheme
    HorizontalDivider(color=colors.outlineVariant)
    Row(Modifier.fillMaxWidth().background(colors.surfaceContainerLow).padding(horizontal=6.dp)) {
        val icons=listOf(Icons.Outlined.Devices,Icons.Outlined.Dashboard,Icons.Outlined.RateReview,Icons.Outlined.Tune)
        listOf("控制","工作台","审阅","设置").forEachIndexed { i,label ->
            val selectedNow=i==page
            val ink=if(selectedNow) colors.primary else colors.onSurfaceVariant
            Column(Modifier.weight(1f).semantics { selected=selectedNow }.clickable(role=Role.Tab){ select(i) }.padding(bottom=7.dp),horizontalAlignment=Alignment.CenterHorizontally){
                Box(Modifier.size(32.dp,3.dp).background(if(selectedNow) ink else Color.Transparent,CircleShape))
                Spacer(Modifier.height(8.dp))
                Box {
                    Icon(icons[i],null,Modifier.size(22.dp),tint=ink)
                    if(i==2 && pending>0) Box(Modifier.align(Alignment.TopEnd).offset(x=5.dp).size(7.dp).background(colors.error,CircleShape).semantics { contentDescription="$pending 份待反馈" })
                }
                Text(label,fontSize=12.sp,color=ink,fontWeight=if(selectedNow) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

@Composable internal fun StudioLink(label:String, hint:String, go:()->Unit) {
    val c=MaterialTheme.colorScheme
    Column {
        HorizontalDivider(color=c.outlineVariant)
        Row(Modifier.fillMaxWidth().clickable(role=Role.Button,onClick=go).padding(vertical=12.dp),verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text(label,fontWeight=FontWeight.SemiBold);Text(hint,color=c.onSurfaceVariant,fontSize=13.sp) }
            Icon(Icons.Outlined.ChevronRight,null,tint=c.onSurfaceVariant)
        }
    }
}

@Composable internal fun DisplayStage(s:BackgroundOperation.State,active:Boolean, primaryDisplay:Boolean) {
    if (!active) return
    val owner=s.ownerSessionId
    val present=s.displayId!=null
    val manual=present && BackgroundOperation.manuallyOpened()
    val ink=Color(0xFF87ECD3)
    val mode=modeOf(s)
    val show=remember(s.displayId,s.generation,owner) { mutableStateOf(false) }
    val waitHint by produceState("",s.displayId,s.generation) {
        if (present) while(true){ value=BackgroundOperation.queueHint(); kotlinx.coroutines.delay(2000) }
    }
    val offered=present && !manual && s.idle && s.takeoverSessionId==null && BackgroundOperation.holding()==0 && !BackgroundOperation.isTaskActive(owner)
    val label=when {s.userStopped -> "AI 已停止"; !present -> "副屏待命"; offered -> "等待 AI 接手"; s.powerSaving -> "省电暂停"; manual -> "手动副屏"; else -> Palette.word(mode)}
    Box(Modifier.fillMaxWidth().height(if(present && show.value) 310.dp else 210.dp).clip(RoundedCornerShape(24.dp)).background(Brush.radialGradient(listOf(Color(0xFF204149),Color(0xFF0E1922)))),contentAlignment=Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val unit=16.dp.toPx();var x=unit
            while(x<size.width){ var y=unit;while(y<size.height){ drawCircle(Color(0x305C8996),.85.dp.toPx(),Offset(x,y));y+=unit };x+=unit }
            if(!show.value || owner==null || s.powerSaving){
                val w=70.dp.toPx();val h=108.dp.toPx();val left=center.x-w/2;val top=center.y-h/2
                val corner=CornerRadius(w*.19f);val stroke=Stroke(1.4.dp.toPx())
                drawRoundRect(ink.copy(alpha=.36f),Offset(left-12.dp.toPx(),top-7.dp.toPx()),Size(w,h),corner,stroke)
                drawRoundRect(Color(0xFF152A33),Offset(left,top),Size(w,h),corner)
                drawRoundRect(ink,Offset(left,top),Size(w,h),corner,stroke)
                drawLine(ink,Offset(left+w*.35f,top+h*.91f),Offset(left+w*.65f,top+h*.91f),2.dp.toPx())
                for(i in 0..2) drawLine(ink.copy(alpha=1f-i*.28f),Offset(left+w*.2f,top+h*(.31f+i*.13f)),Offset(left+w*(.8f-i*.1f),top+h*(.31f+i*.13f)),3.dp.toPx())
            }
        }
        Text(if(present) "DISPLAY  /  ${s.displayId}" else "ATVSX   /   STANDBY",Modifier.align(Alignment.TopStart).padding(15.dp),fontSize=11.sp,fontFamily=FontFamily.Monospace,color=ink)
        if(present && owner!=null && !s.powerSaving && primaryDisplay){
            if(show.value) key(owner,s.generation){VScreenLiveFrame(owner,Modifier.padding(top=40.dp,bottom=54.dp).fillMaxSize(),interactive=false)}
            val scope=rememberCoroutineScope()
            var checking by remember(owner,s.generation){mutableStateOf(false)}
            var result by remember(owner,s.generation){mutableStateOf("")}
            Row(Modifier.align(Alignment.BottomCenter)) {
                TextButton(onClick={show.value=!show.value;result=""}){Text(if(show.value)"隐藏预览" else "查看实时画面",color=ink)}
                if(show.value && !s.userStopped && s.takeoverSessionId==null) TextButton(enabled=!checking,onClick={
                    checking=true
                    scope.launch {
                        try {
                            result=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){
                                val d=BackgroundOperation.previewDisplayFor(owner)
                                if(d==null || d.generation!=s.generation) "画面已切换" else {
                                    val now=android.os.SystemClock.elapsedRealtime()
                                    val f=d.awaitFrameAfterInfo(now,180)
                                    val refreshed=f?.fresh==true || d.refreshIfStale(f?.ageMs ?: -1L,{
                                        val current=BackgroundOperation.state.value
                                        !current.userStopped && current.takeoverSessionId==null && BackgroundOperation.previewDisplayFor(owner)===d
                                    }) { com.kilon.agentvscreen.cmd.LayoutInspector.refreshReport(owner,d) }
                                    if(refreshed) "已更新" else "未确认新帧"
                                }
                            }
                        } finally { checking=false }
                    }
                }){Text(if(checking) "刷新中…" else "刷新画面",color=ink)}
            }
            if(show.value && result.isNotEmpty()) Text(result,Modifier.align(Alignment.TopEnd).padding(14.dp),color=ink,fontSize=12.sp)
        }
    }
    Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
        Text(label,fontWeight=FontWeight.Bold,fontSize=25.sp)
        if(waitHint.isNotEmpty()) Text(waitHint,fontSize=13.sp,color=MaterialTheme.colorScheme.primary)
        val detail=if(present) listOfNotNull(s.agentTitle,"${s.screenWidth} × ${s.screenHeight}",when { manual -> "由你持有"; offered -> "页面已保留"; else -> owner?.let{"会话 $it"} }).joinToString("  ·  ") else "选择应用开始，或等待 AI 发起任务。"
        Text(detail,color=MaterialTheme.colorScheme.onSurfaceVariant,fontSize=13.sp)
    }
    if(primaryDisplay && present && !manual && !offered && !s.userStopped) OutlinedButton(onClick={BackgroundOperation.userStop()}) { Text("停止 AI",color=MaterialTheme.colorScheme.error) }
}

@Composable internal fun ReviewSummary(drafts:List<DesignDraft>,open:(String?)->Unit){
    val count=drafts.count{it.feedback==null}
    val c=MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(c.surfaceContainer).padding(20.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Icon(Icons.Outlined.RateReview,null,Modifier.size(32.dp),tint=c.primary)
        Text(if(drafts.isEmpty())"还没有设计稿" else "$count 份待反馈",fontSize=23.sp,fontWeight=FontWeight.Bold)
        Text(if(drafts.isEmpty())"AI 提交的截图与修改建议会出现在这里。" else "共 ${drafts.size} 个版本 · 在原图上核对修改位置，再提交意见。",color=c.onSurfaceVariant)
        Button(onClick={open(null)}) { Text("打开设计稿面板") }
    }
    drafts.forEach { draft ->
        StudioLink(draft.title,"V${draft.version}  ·  ${draft.regions.size} 处标注  ·  "+if(draft.feedback==null)"待反馈" else "已反馈") { open(draft.revisionId) }
    }
    Text("反馈只生成回执，不会直接修改应用。",fontSize=13.sp,color=c.onSurfaceVariant)
}

@Composable internal fun StudioTheme(content:@Composable ()->Unit) {
    val colors = if (isSystemInDarkTheme()) darkColorScheme(
        primary=Color(0xFF87ECD3), onPrimary=Color(0xFF062920), primaryContainer=Color(0xFF163C37), onPrimaryContainer=Color(0xFFB3F8E6),
        secondary=Color(0xFF9FC8D9),secondaryContainer=Color(0xFF20323B),onSecondaryContainer=Color(0xFFD7EAF3),
        background=Color(0xFF0D131A),surface=Color(0xFF0D131A),surfaceContainer=Color(0xFF162129),
        surfaceContainerLow=Color(0xFF101820),surfaceContainerHigh=Color(0xFF202E37),outlineVariant=Color(0xFF30404B),
        onSurface=Color(0xFFEDF4F7),onSurfaceVariant=Color(0xFFB1C3CD),error=Color(0xFFFFAAA0))
    else lightColorScheme(primary=Color(0xFF006956),onPrimary=Color.White,primaryContainer=Color(0xFFB4F3DF),
        secondaryContainer=Color(0xFFDDEBE9),onSecondaryContainer=Color(0xFF13342D),surface=Color(0xFFF3F8F7),
        background=Color(0xFFF3F8F7),surfaceContainer=Color.White,surfaceContainerLow=Color(0xFFEAF3F1),surfaceContainerHigh=Color(0xFFE6F0EE))
    MaterialTheme(colorScheme=colors){Surface(Modifier.fillMaxSize(),color=colors.background,content=content)}
}
