package com.kilon.agentvscreen.core

/** In-memory requests. Access only while holding BackgroundOperation's display lock. */
internal class DisplayRelay(private val clock: () -> Long) {
    data class Request(val sid:String, val id:Long, val note:String, val expiry:Long)
    private val q=mutableListOf<Request>()
    private var seq=0L
    private var due=0L
    private var estimate=0L
    private var answer=""
    private var generation=-1L
    private var display=-1
    fun sync(id:Int?, gen:Long, available:Boolean) {
        if(id==null || display!=id || generation!=gen){q.clear();due=0;estimate=0;answer="";display=id?:-1;generation=gen}
        val now=clock()
        if(due>0 && now>=due){if(q.isNotEmpty())q.removeAt(0);due=0}
        val prior=q.firstOrNull()
        q.removeAll { it.expiry<=now && !(due>0 && it===prior) }
        if(prior!==q.firstOrNull()){answer="";estimate=0}
        if(q.isEmpty()){due=0;estimate=0;answer=""}
        else if(available && due==0L){due=now+45000;estimate=0;answer=""}
    }
    fun request(sid:String,note:String):Boolean {
        if(q.any{it.sid==sid})return true
        if(q.size>=16)return false
        q+=Request(sid,++seq,note,clock()+900000);return true
    }
    fun cancel(sid:String){ if(q.firstOrNull()?.sid==sid){due=0;answer="";estimate=0};q.removeAll{it.sid==sid} }
    fun eta(seconds:Int,note:String){estimate=clock()+seconds*1000L;answer=note}
    fun position(sid:String)=q.indexOfFirst{it.sid==sid}+1
    fun reserved()=if(due==0L)null else q.firstOrNull()?.sid
    fun acquired(sid:String){cancel(sid);estimate=0;answer=""}
    fun remaining()=((due-clock()+999)/1000).coerceAtLeast(0)
    fun etaLeft()=((estimate-clock()+999)/1000).coerceAtLeast(0)
    fun reply()=answer
    fun head()=q.firstOrNull()
    fun count()=q.size
}
