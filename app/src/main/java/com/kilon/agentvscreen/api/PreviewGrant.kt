package com.kilon.agentvscreen.api

/** Local previews stay local. A named, authenticated MCP client may request temporary editing. */
internal class PreviewGrant(private val now:()->Long) {
    data class Ticket(val session:String,val revision:Long,val serial:Long,val until:Long)
    var epoch=0L
        private set
    var pending:Ticket?=null
        private set
    var allowed:Ticket?=null
        private set
    private var serial=0L
    fun clear(){pending=null;allowed=null;epoch++}
    fun sweep(){if((pending?:allowed)?.let{now()>=it.until}==true)clear()}
    fun request(s:String,rev:Long):Ticket? {
        sweep()
        if(s.isBlank() || s=="default" || s=="/local" || allowed!=null)return null
        pending?.let{return it.takeIf{it.session==s && it.revision==rev}}
        return Ticket(s,rev,++serial,now()+60000).also{pending=it}
    }
    fun decide(ticket:Ticket,rev:Long,yes:Boolean):Boolean {
        sweep();if(pending!=ticket || rev!=ticket.revision)return false
        clear();if(yes)allowed=ticket.copy(until=now()+300000);return true
    }
    fun permits(s:String,rev:Long,op:String):Boolean {
        val t=allowed?:return false
        return now()<t.until && t.session==s && t.revision==rev && (op in RenderDom.verbs || op=="capture" || op=="status")
    }
}
