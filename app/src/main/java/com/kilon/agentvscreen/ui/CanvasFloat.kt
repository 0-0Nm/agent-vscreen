package com.kilon.agentvscreen.ui

import android.app.*
import android.content.*
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.*
import android.provider.Settings
import android.view.*
import android.widget.*
import androidx.core.app.NotificationCompat
import com.kilon.agentvscreen.api.RenderStudio
import com.kilon.agentvscreen.api.PreviewGrant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.math.*

internal object CanvasBounds {
    const val MOTION_MS = 10_000L
    fun allowMotion(now:Long, until:Long, samePage:Boolean, visible:Boolean, unlocked:Boolean) =
        now < until && samePage && visible && unlocked
    fun remaining(until:Long,now:Long) = seconds(until,now).coerceIn(0L,MOTION_MS/1000L)
    fun delayMs(cost:Long) = (66L - cost.coerceAtLeast(0)).coerceAtLeast(32L)
    fun clamp(pos:Int, available:Int, size:Int)=pos.coerceIn(0,maxOf(0,available-size))
    fun edge(x:Int,available:Int,size:Int)=if(x+size/2<available/2) 0 else maxOf(0,available-size)
    fun seconds(until:Long,now:Long)=((until-now).coerceAtLeast(0L)+999)/1000
}

/** Human opt-in only. No accessibility service or AI command can open this overlay. */
internal object CanvasFloat {
    private const val NOTE=27904
    private const val CHANNEL="preview-grant-v1"
    private val visible=MutableStateFlow(false)
    val showing=visible.asStateFlow()
    private var service:Service?=null
    private var collector:Job?=null
    private var panel:Panel?=null
    private var last:PreviewGrant.Ticket?=null
    private var locked=false
    private val lockReceiver=object:BroadcastReceiver(){
        override fun onReceive(c:Context,i:Intent){
            locked=i.action==Intent.ACTION_SCREEN_OFF
            if(locked) panel?.stopMotion()
            panel?.root?.visibility=if(locked)View.INVISIBLE else View.VISIBLE
        }
    }
    fun attach(s:Service){
        service=s
        runCatching { androidx.core.content.ContextCompat.registerReceiver(s,lockReceiver,IntentFilter().apply {addAction(Intent.ACTION_SCREEN_OFF);addAction(Intent.ACTION_USER_PRESENT)},androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED) }
        collector=CoroutineScope(Dispatchers.Main+SupervisorJob()).launch {
            RenderStudio.preview.collect { p ->
                val t=p.request?:p.access
                if(last!=t){last=t;notifyGrant(s,p)}
                runCatching { panel?.bind(p) }.onFailure { hide() }
            }
        }
    }
    fun detach(){
        collector?.cancel();collector=null;hide();last=null
        service?.let { s->runCatching{s.unregisterReceiver(lockReceiver)};runCatching{s.getSystemService(NotificationManager::class.java)?.cancel(NOTE)} }
        service=null
    }
    private fun intent(c:Context,t:PreviewGrant.Ticket)=Intent(c,PreviewConsentActivity::class.java)
        .putExtra("id",t.serial).putExtra("rev",t.revision).putExtra("until",t.until)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
    private fun notifyGrant(s:Service,p:RenderStudio.Preview){
        runCatching {
            val nm=s.getSystemService(NotificationManager::class.java)?:return;val t=p.request?:p.access
            nm.cancel(NOTE);if(t==null || !nm.areNotificationsEnabled())return
            nm.createNotificationChannel(NotificationChannel(CHANNEL,"预览调试授权",NotificationManager.IMPORTANCE_HIGH))
            val open=PendingIntent.getActivity(s,t.serial.toInt(),intent(s,t),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val pending=p.request!=null
            nm.notify(NOTE,NotificationCompat.Builder(s,CHANNEL).setSmallIcon(com.kilon.agentvscreen.R.drawable.ic_stat)
                .setContentTitle(if(pending)"ATVSX · 有调试申请" else "ATVSX · 预览调试中")
                .setContentText(if(pending)"点击核对请求 #${t.serial}，不会自动授权" else "点击查看或收回调试权")
                .setContentIntent(open).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setOngoing(!pending)
                .setTimeoutAfter((t.until-SystemClock.elapsedRealtime()).coerceAtLeast(1L)).build())
        }
    }
    fun hide(){val old=panel;panel=null;visible.value=false;old?.remove()}
    fun show():String {
        val s=service?:return "请先开启后台服务"
        if(!Settings.canDrawOverlays(s))return "需允许悬浮窗权限"
        if(panel!=null)return "已开启"
        return try {
            val display=requireNotNull(s.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY))
            val c=s.createWindowContext(display,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,null)
            locked=s.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked!=false
            panel=Panel(c);panel?.add();visible.value=true;"已开启 · 拖标题移动，点标题收起，▶ 看 10 秒动效"
        }catch(_:Exception){hide();"系统未允许显示预览窗，请检查悬浮窗权限"}
    }
    private class Panel(val c:Context){
        val wm=requireNotNull(c.getSystemService(WindowManager::class.java))
        fun dp(n:Int)=(n*c.resources.displayMetrics.density).roundToInt()
        val mint=Color.rgb(137,237,209)
        val root=LinearLayout(c).apply {
            orientation=LinearLayout.VERTICAL;outlineProvider=ViewOutlineProvider.BACKGROUND;clipToOutline=true
            background=GradientDrawable().apply{cornerRadius=dp(19).toFloat();setColor(Color.rgb(14,28,36));setStroke(dp(1),Color.rgb(53,84,89))}
            elevation=dp(9).toFloat();setPadding(dp(3),dp(2),dp(3),dp(2))
        }
        val lp=WindowManager.LayoutParams(dp(234),dp(340),WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_SECURE,PixelFormat.TRANSLUCENT).apply {
            gravity=Gravity.TOP or Gravity.LEFT;title="ATVSX Live Canvas";x=dp(90);y=dp(110)
        }
        fun label(size:Float,t:String)=TextView(c).apply {setTextColor(mint);textSize=size;text=t;gravity=Gravity.CENTER;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END;setPadding(dp(3),0,dp(3),0)}
        val bar=LinearLayout(c);val handle=label(13f,"ATVSX");val resize=label(20f,"↔");val close=label(21f,"×")
        val body=FrameLayout(c);val image=ImageView(c).apply{scaleType=ImageView.ScaleType.FIT_CENTER;contentDescription="工作台预览快照"}
        val empty=label(13f,"等待第一张快照")
        val foot=label(12f,"");var mini=false;var wide=false;var right=true
        val handler=Handler(Looper.getMainLooper())
        val tick=object:Runnable{override fun run(){if(panel===this@Panel)bind(RenderStudio.preview.value)}}
        private val play=label(18f,"▶").apply {
            background=GradientDrawable().apply { cornerRadius=dp(14).toFloat();setColor(Color.rgb(25,60,64)) }
            isFocusable=true
        }
        private var until=0L
        private var revision=-1L
        private val keyguard=c.getSystemService(KeyguardManager::class.java)
        private val power=c.getSystemService(PowerManager::class.java)
        private fun unlocked() = !locked && keyguard?.isKeyguardLocked==false && power?.isInteractive==true
        private fun canDraw()=CanvasBounds.allowMotion(SystemClock.elapsedRealtime(),until,
            revision==RenderStudio.preview.value.revision && RenderStudio.latest!=null,
            panel===this && !mini && root.isAttachedToWindow && root.isShown && root.windowVisibility==View.VISIBLE,unlocked())
        private val motion:View=object:View(c) {
            init { visibility=View.GONE; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            override fun onDraw(canvas:Canvas){
                val start=SystemClock.elapsedRealtime()
                if(!canDraw() || !runCatching { RenderStudio.drawLocalMotion(canvas,width,height,revision) }.getOrDefault(false)) {
                    this@Panel.handler.removeCallbacks(finishMotion);this@Panel.handler.post(finishMotion);return
                }
                this@Panel.handler.removeCallbacks(refreshMotion)
                this@Panel.handler.postDelayed(refreshMotion,CanvasBounds.delayMs(SystemClock.elapsedRealtime()-start))
            }
            override fun onDetachedFromWindow(){
                super.onDetachedFromWindow()
                if(until!=0L) stopMotion()
            }
        }
        private val refreshMotion=Runnable { if(canDraw()) motion.invalidate() else stopMotion() }
        private val finishMotion=Runnable { stopMotion() }
        private val countdown=object:Runnable {
            override fun run(){
                if(!canDraw()){stopMotion();return}
                val left=CanvasBounds.remaining(until,SystemClock.elapsedRealtime())
                handle.text="动效 ${left}s −"
                handler.postDelayed(this,1000L)
            }
        }
        private fun startMotion(){
            if(mini || !unlocked() || panel!==this || RenderStudio.latest==null)return
            revision=RenderStudio.preview.value.revision
            until=SystemClock.elapsedRealtime()+CanvasBounds.MOTION_MS
            play.setTextColor(Color.rgb(255,208,140));play.text="■";play.contentDescription="停止连续预览，返回快照"
            handler.removeCallbacks(countdown);handler.post(countdown)
            image.visibility=View.INVISIBLE
            motion.setLayerType(View.LAYER_TYPE_SOFTWARE,null)
            motion.visibility=View.VISIBLE
            handler.postDelayed(finishMotion,CanvasBounds.MOTION_MS)
            motion.invalidate()
        }
        fun stopMotion(){
            until=0L;revision=-1L;handler.removeCallbacks(countdown)
            handler.removeCallbacks(refreshMotion);handler.removeCallbacks(finishMotion)
            motion.visibility=View.GONE;motion.setLayerType(View.LAYER_TYPE_NONE,null)
            image.visibility=View.VISIBLE
            play.setTextColor(mint);play.text="▶";play.contentDescription="连续预览当前页面 10 秒"
            if(!mini)handle.text="画布 #${RenderStudio.preview.value.frame}  −"
        }
        fun add(){
            play.contentDescription="连续预览当前页面 10 秒"
            play.setOnClickListener { if(until!=0L)stopMotion() else startMotion() }
            root.addView(bar,-1,dp(48));bar.addView(handle,LinearLayout.LayoutParams(0,-1,1f));bar.addView(play,dp(48),-1);bar.addView(resize,dp(48),-1);bar.addView(close,dp(48),-1)
            root.addView(body,LinearLayout.LayoutParams(-1,0,1f));body.addView(image,-1,-1);body.addView(motion,-1,-1);body.addView(empty,-1,-1);root.addView(foot,-1,dp(48))
            handle.contentDescription="拖动移动，轻点收起或展开";resize.contentDescription="切换预览大小";close.contentDescription="隐藏浮窗，保留工作台"
            close.setOnClickListener{hide()};resize.setOnClickListener{wide=!wide;fit()}
            handle.setOnClickListener{mini=!mini;bind(RenderStudio.preview.value);fit()}
            var startX=0f;var startY=0f;var bx=0;var by=0;var drag=false
            val slop=ViewConfiguration.get(c).scaledTouchSlop
            handle.setOnTouchListener { v,e ->
                when(e.actionMasked){
                    MotionEvent.ACTION_DOWN->{startX=e.rawX;startY=e.rawY;bx=lp.x;by=lp.y;drag=false}
                    MotionEvent.ACTION_MOVE->{val dx=e.rawX-startX;val dy=e.rawY-startY;if(dx*dx+dy*dy>slop*slop)drag=true;if(drag){lp.x=bx+dx.roundToInt();lp.y=by+dy.roundToInt();fit(false)}}
                    MotionEvent.ACTION_UP->if(!drag)v.performClick() else {right=CanvasBounds.edge(lp.x,available().first,lp.width)>0;fit()}
                    MotionEvent.ACTION_CANCEL->fit()
                };true
            }
            root.visibility=if(locked)View.INVISIBLE else View.VISIBLE
            bind(RenderStudio.preview.value);fit();wm.addView(root,lp)
            var oldBounds=available()
            root.setOnApplyWindowInsetsListener { _,ins ->
                val next=available()
                if(oldBounds!=next){oldBounds=next;root.post{if(panel===this)fit()}}
                ins
            }
        }
        fun available():Pair<Int,Int>{val m=wm.currentWindowMetrics;val inset=m.windowInsets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout());return (m.bounds.width()-inset.left-inset.right).coerceAtLeast(1) to (m.bounds.height()-inset.top-inset.bottom).coerceAtLeast(1)}
        fun fit(snap:Boolean=true){runCatching {
            val (w,h)=available();val extra=if(foot.visibility==View.VISIBLE)48 else 0
            lp.width=minOf(w,dp(if(mini)154 else if(wide)326 else 232));lp.height=minOf(h,dp((if(mini)52 else if(wide)490 else 324)+extra))
            lp.x=CanvasBounds.clamp(if(snap) (if(right)w else 0) else lp.x,w,lp.width);lp.y=CanvasBounds.clamp(lp.y,h,lp.height)
            if(root.isAttachedToWindow)wm.updateViewLayout(root,lp)
        }.onFailure{hide()}}
        fun bind(p:RenderStudio.Preview){
            handler.removeCallbacks(tick);val t=p.request?:p.access;val prev=foot.visibility
            if(until!=0L && (mini || p.revision!=revision || p.image==null || locked))stopMotion()
            play.visibility=if(mini || p.image==null)View.GONE else View.VISIBLE
            resize.visibility=if(mini)View.GONE else View.VISIBLE;body.visibility=resize.visibility
            image.setImageBitmap(if(mini)null else p.image);empty.visibility=if(p.image==null)View.VISIBLE else View.GONE
            handle.text=if(mini)"◉  #${p.frame}  ＋" else if(until!=0L) "动效 ${CanvasBounds.remaining(until,SystemClock.elapsedRealtime())}s −" else "画布 #${p.frame}  −"
            foot.visibility=if(t==null)View.GONE else View.VISIBLE
            if(t!=null){val left=CanvasBounds.seconds(t.until,SystemClock.elapsedRealtime());val pending=p.request!=null
                foot.text=if(pending)"核对申请 #${t.serial} · ${left}s" else "收回调试 · ${left}s"
                foot.setTextColor(if(pending)Color.rgb(255,205,131) else mint)
                foot.setOnClickListener { if(pending)runCatching {c.startActivity(intent(c,t))} else RenderStudio.revoke(t) }
                handler.postDelayed(tick,1000)
            }else foot.setOnClickListener(null)
            if(prev!=foot.visibility && root.isAttachedToWindow)fit()
        }
        fun remove(){stopMotion();handler.removeCallbacks(tick);image.setImageDrawable(null);runCatching{wm.removeViewImmediate(root)}}
    }
}
