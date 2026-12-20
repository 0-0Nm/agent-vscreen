package com.kilon.agentvscreen.ui

import android.app.Activity
import android.app.KeyguardManager
import android.os.*
import android.view.*
import android.widget.*
import com.kilon.agentvscreen.api.RenderStudio

/** A user-initiated private dialog. Never approve from an overlay or secondary display. */
class PreviewConsentActivity:Activity(){
    private val main=Handler(Looper.getMainLooper())
    private fun trusted()=display?.displayId==Display.DEFAULT_DISPLAY && getSystemService(KeyguardManager::class.java)?.isKeyguardLocked==false
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if(Build.VERSION.SDK_INT>=31)window.setHideOverlayWindows(true)
        if(!trusted()){finish();return}
        val initial=RenderStudio.preview.value
        val ticket=initial.request?:initial.access
        if(ticket==null || ticket.serial!=intent.getLongExtra("id",-1L) || ticket.revision!=intent.getLongExtra("rev",-1L) || ticket.until!=intent.getLongExtra("until",-1L)){finish();return}
        val pending=initial.request!=null
        fun current():Boolean {
            val p=RenderStudio.preview.value
            return p.local && (if(pending)p.request else p.access)==ticket && ticket.until>SystemClock.elapsedRealtime()
        }
        val pad=(20*resources.displayMetrics.density).toInt()
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(pad,pad,pad,pad)}
        title=if(pending)"ATVSX · 调试请求" else "ATVSX · 调试授权"
        fun label(t:String,sz:Float)=TextView(this).apply{text=t;textSize=sz;setPadding(0,0,0,pad/2);layout.addView(this,-1,-2)}
        label("${ticket.session}  ·  #${ticket.serial}",19f)
        val count=label("",14f)
        label("预览版本 ${ticket.revision} ｜ 允许读取页面与控制台、模拟输入和调整样式。不能替换工程或读取手机目录。会话名不是身份认证，请与发起方核对。",15f)
        fun button(t:String,action:()->Unit){
            val b=Button(this);b.text=t;b.filterTouchesWhenObscured=true
            b.setOnClickListener { if(trusted() && hasWindowFocus() && current())action();finish() }
            layout.addView(b,-1,-2)
        }
        if(pending){
            button("拒绝"){RenderStudio.decide(ticket,false)}
            button("允许本次调试 · 5 分钟"){
                if(!RenderStudio.decide(ticket,true))Toast.makeText(this,"请求已失效或 AI 已暂停",Toast.LENGTH_SHORT).show()
            }
        }else button("收回调试权"){RenderStudio.revoke(ticket)}
        setContentView(ScrollView(this).apply{addView(layout)})
        main.post(object:Runnable{override fun run(){
            if(!current() || !trusted()){finish();return}
            count.text="剩余 ${CanvasBounds.seconds(ticket.until,SystemClock.elapsedRealtime())} 秒"
            main.postDelayed(this,500L)
        }})
    }
    override fun dispatchTouchEvent(ev:MotionEvent):Boolean {
        if(ev.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)!=0)return true
        return super.dispatchTouchEvent(ev)
    }
    override fun onDestroy(){main.removeCallbacksAndMessages(null);super.onDestroy()}
}
