package com.kilon.agentvscreen.api

import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal data class DesignRect(val x:Int, val y:Int, val width:Int, val height:Int, val cornerRadius:Int = 0)
internal data class DesignRegion(val id:String, val originalRect:DesignRect, val label:String,
    val proposedRect:DesignRect? = null, val summary:String? = null, val description:String? = null) {
    val x get() = originalRect.x
    val y get() = originalRect.y
    val width get() = originalRect.width
    val height get() = originalRect.height
}
internal data class DesignFeedback(val decision:String, val regionId:String?, val text:String)
internal class DesignImage(val width:Int, val height:Int, val jpeg:ByteArray)
internal class DesignCaptureUnavailable(val reason: String? = null) : IllegalArgumentException()
internal data class DesignDraft(val id:String, val revisionId:String, val version:Int, val title:String,
    val width:Int, val height:Int, val regions:List<DesignRegion>, val image:DesignImage, val feedback:DesignFeedback? = null,
    val schemaVersion:Int = 1)

/** Bounded process-local store; no live display access, file paths, scripts or image fetches. */
internal class DesignStore(private val now:() -> Long = { System.nanoTime()/1_000_000 }) {
    private data class Capture(val owner:String,val created:Long,val image:DesignImage)
    private val captures = linkedMapOf<String,Capture>()
    @Synchronized fun retain(owner:String,image:DesignImage):String {
        require(image.width in 100..4096 && image.height in 100..4096 && image.jpeg.size in 1..524288)
        while (captures.size >= 4) captures.remove(captures.keys.first())
        return UUID.randomUUID().toString().also { captures[it]=Capture(owner,now(),image) }
    }
    private data class Entry(val owner:String, val key:String, val requestId:String, val payload:String, val draft:DesignDraft)
    @Synchronized fun imageFor(owner:String,id:String):DesignImage? =
        captures[id]?.takeIf { it.owner == owner && now()-it.created in 0L until 300_000L }?.image
    private var entries = listOf<Entry>()
    private val state = MutableStateFlow<List<DesignDraft>>(emptyList())
    val inbox = state.asStateFlow()
    private fun publish() { state.value = entries.map { it.draft } }
    private fun text(v:Any?, max:Int, multiline:Boolean = false):String = (v as? String)?.trim()?.takeIf {
        it.isNotEmpty() && it.length <= max && it.none { c -> (c.isISOControl() && !(multiline && c.code == 10)) || Character.getType(c) == Character.FORMAT.toInt() }
    } ?: throw IllegalArgumentException()
    private fun ident(v:Any?):String = text(v,80).also { require(it.matches(Regex("[A-Za-z0-9_-]+"))) }
    private fun int(v:Any?, min:Int, max:Int):Int = (v as? Number)?.let {
        val n = it.toDouble(); n.toInt().takeIf { i -> i.toDouble() == n && i in min..max }
    } ?: throw IllegalArgumentException()
    private fun keys(j:JSONObject, allowed:Set<String>) { require(j.keys().asSequence().all { it in allowed }) }
    private fun rect(j:JSONObject, width:Int, height:Int, rounded:Boolean):DesignRect {
        keys(j, if (rounded) setOf("x","y","width","height","cornerRadius") else setOf("x","y","width","height"))
        val x = int(j.opt("x"),0,width-1); val y = int(j.opt("y"),0,height-1)
        val w = int(j.opt("width"),1,width-x); val h = int(j.opt("height"),1,height-y)
        val radius = if (j.has("cornerRadius")) int(j.opt("cornerRadius"),0,minOf(w,h)/2) else 0
        return DesignRect(x,y,w,h,radius)
    }
    @Synchronized fun submit(owner:String, payload:String):JSONObject {
        require(payload.length in 2..16384)
        val o = JSONObject(payload)
        keys(o, setOf("requestId","title","width","height","regions","designId","parentRevisionId","reviewKey","captureId","schemaVersion"))
        val schema = if (o.has("schemaVersion")) int(o.opt("schemaVersion"),1,2) else 1
        val request = ident(o.get("requestId"))
        val title = text(o.get("title"),80)
        val captureId = ident(o.opt("captureId"))
        val width = int(o.get("width"),100,4096); val height = int(o.get("height"),100,4096)
        val list = o.getJSONArray("regions"); require(list.length() in 1..32)
        val regions = List(list.length()) { i ->
            val r = list.getJSONObject(i)
            if (schema == 2) {
                keys(r,setOf("id","label","originalRect","proposedRect","summary","description"))
                val original = r.optJSONObject("originalRect") ?: throw IllegalArgumentException()
                val proposed = r.optJSONObject("proposedRect") ?: throw IllegalArgumentException()
                DesignRegion(ident(r.opt("id")),rect(original,width,height,false),text(r.opt("label"),120),
                    rect(proposed,width,height,true),text(r.opt("summary"),120),text(r.opt("description"),2000,true))
            } else {
                keys(r,setOf("id","x","y","width","height","label"))
                val x = int(r.opt("x"),0,width-1); val y = int(r.opt("y"),0,height-1)
                DesignRegion(ident(r.opt("id")),DesignRect(x,y,int(r.opt("width"),1,width-x),
                    int(r.opt("height"),1,height-y)),text(r.opt("label"),120))
            }
        }
        require(regions.map { it.id }.toSet().size == regions.size)
        val existing = entries.firstOrNull { it.owner == owner && it.requestId == request }
        if (existing != null) { require(existing.payload == payload); return JSONObject().put("ok",true).put("duplicate",true).put("designId",existing.draft.id)
                .put("revisionId",existing.draft.revisionId).put("schemaVersion",existing.draft.schemaVersion).put("receipt_only",true) }
        val image = imageFor(owner,captureId)
            ?: throw DesignCaptureUnavailable()
        require(image.width == width && image.height == height)
        val revision = o.has("designId") || o.has("parentRevisionId") || o.has("reviewKey")
        val parent = if (revision) {
            val id = ident(o.get("designId")); val prev = ident(o.get("parentRevisionId")); val key = ident(o.get("reviewKey"))
            entries.firstOrNull { it.draft.id == id }?.also {
                require(it.owner == owner && it.key == key && it.draft.revisionId == prev && it.draft.version < 5)
            } ?: throw IllegalArgumentException()
        } else null
        require(entries.size < 50 && (parent != null || entries.map { it.draft.id }.toSet().size < 10))
        val entry = Entry(owner,parent?.key ?: UUID.randomUUID().toString(),request,payload,
            DesignDraft(parent?.draft?.id ?: "design-${UUID.randomUUID()}",UUID.randomUUID().toString(),
                (parent?.draft?.version ?: 0)+1,title,width,height,regions,image,schemaVersion = schema))
        entries = listOf(entry) + entries; publish(); return output(entry,true)
    }
    @Synchronized fun review(owner:String,id:String,revision:String,key:String):JSONObject? =
        entries.firstOrNull { it.owner == owner && it.key == key && it.draft.id == id && it.draft.revisionId == revision }?.let { output(it,false) }

    @Synchronized fun respond(id:String, revision:String, decision:String, regionId:String?, text:String):Boolean {
        if (decision !in setOf("DESIGN_APPROVED","NEEDS_CHANGES","REJECTED") || text.length > 500) return false
        val idx = entries.indexOfFirst { it.draft.id == id && it.draft.revisionId == revision }; if (idx < 0) return false
        val e = entries[idx]
        if (e.draft.feedback != null || (regionId != null && e.draft.regions.none { it.id == regionId })) return false
        entries = entries.toMutableList().apply { set(idx,e.copy(draft=e.draft.copy(feedback=DesignFeedback(decision,regionId,text.trim())))) }
        publish(); return true
    }
    private fun output(e:Entry, includeKey:Boolean):JSONObject = JSONObject().apply {
        val d=e.draft; put("ok",true); put("designId",d.id); put("revisionId",d.revisionId); put("version",d.version); put("schemaVersion",d.schemaVersion)
        put("status",d.feedback?.decision ?: "PENDING"); put("receipt_only",true); put("retention","process_only")
        if(includeKey) put("reviewKey",e.key)
        d.feedback?.let { put("feedback", JSONObject().put("decision",it.decision).put("regionId",it.regionId ?: JSONObject.NULL).put("text",it.text)) }
    }
}

internal object DesignInbox {
    private val store = DesignStore()
    val inbox = store.inbox
    fun retain(owner:String,image:DesignImage) = store.retain(owner,image)
    fun imageFor(owner:String,id:String) = store.imageFor(owner,id)
    fun submit(owner:String,payload:String) = store.submit(owner,payload)
    fun review(owner:String,id:String,revision:String,key:String) = store.review(owner,id,revision,key)
    fun respond(id:String,revisionId:String,decision:String,regionId:String?,text:String) = store.respond(id,revisionId,decision,regionId,text)
}
