package com.kilon.agentvscreen.api

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesignStoreTest {
    private fun payload(s:DesignStore, request:String = "first") = JSONObject("""{"requestId":"$request","title":"Mock","width":360,"height":640,"regions":[{"id":"title","label":"Title","x":0,"y":0,"width":360,"height":60}]}""").put("captureId",s.retain("one",DesignImage(360,640,byteArrayOf(1))))
    private fun revision(s:DesignStore, o:JSONObject, request:String) = payload(s,request).put("designId",o.getString("designId"))
        .put("parentRevisionId",o.getString("revisionId")).put("reviewKey",o.getString("reviewKey"))
    private fun review(s:DesignStore,o:JSONObject, owner:String="one", key:String=o.getString("reviewKey")) =
        s.review(owner,o.getString("designId"),o.getString("revisionId"),key)
    private fun reject(block:() -> Unit) { try { block(); fail("accepted invalid input") } catch (_: IllegalArgumentException) {} }
    @Test fun feedbackIsBoundToExactRevision() {
        val s=DesignStore(); val a=s.submit("one",payload(s).toString()); val b=s.submit("one",revision(s,a,"next").toString())
        assertEquals(2,b.getInt("version")); assertEquals(a.getString("designId"),b.getString("designId"))
        assertTrue(s.respond(a.getString("designId"),a.getString("revisionId"),"NEEDS_CHANGES","title","Move down"))
        assertEquals("NEEDS_CHANGES",review(s,a)!!.getString("status")); assertEquals("PENDING",review(s,b)!!.getString("status"))
        assertFalse(s.respond(a.getString("designId"),a.getString("revisionId"),"DESIGN_APPROVED",null,""))
    }
    @Test fun wrongSessionOrKeyCannotReadOrRevise() {
        val s=DesignStore(); val a=s.submit("one",payload(s).toString())
        assertNull(review(s,a,"two")); assertNull(review(s,a,key="wrong"))
        reject { s.submit("two",revision(s,a,"next").toString()) }
    }
    @Test fun repeatsDoNotDuplicateDraftOrReplayKey() {
        val s=DesignStore();val p=payload(s);val a=s.submit("one",p.toString()); val b=s.submit("one",p.toString())
        assertEquals(a.getString("revisionId"),b.getString("revisionId"));assertFalse(b.has("reviewKey"));assertEquals(1,s.inbox.value.size)
        reject { s.submit("one",p.put("title","Different").toString()) }
    }
    @Test fun outOfBoundsAndUnknownFieldsRejected() {
        val s=DesignStore(); val p=payload(s);p.getJSONArray("regions").getJSONObject(0).put("x",1)
        reject { s.submit("one",p.toString()) }; reject { s.submit("one",payload(s).put("onClick","test").toString()) }
        assertTrue(s.inbox.value.isEmpty())
    }
    @Test fun staleParentAndInvalidFeedbackRejected() {
        val s=DesignStore();val a=s.submit("one",payload(s).toString());s.submit("one",revision(s,a,"next").toString())
        reject { s.submit("one",revision(s,a,"stale").toString()) }
        assertFalse(s.respond(a.getString("designId"),a.getString("revisionId"),"NEEDS_CHANGES","missing","note"))
        assertEquals("PENDING",review(s,a)!!.getString("status"))
    }
    @Test fun missingForeignExpiredOrMisSizedScreenshotCannotPublish() {
        var now=0L; val s=DesignStore { now }; val p=payload(s)
        val id=p.getString("captureId")
        assertNotNull(s.imageFor("one",id)); assertNull(s.imageFor("two",id))
        reject { s.submit("two",p.toString()) }
        reject { s.submit("one",payload(s).put("width",361).toString()) }
        reject { s.submit("one",payload(s).apply { remove("captureId") }.toString()) }
        now=300_000L
        assertNull(s.imageFor("one",id))
        reject { s.submit("one",p.toString()) }
        assertTrue(s.inbox.value.isEmpty())
    }
    @Test fun revisionRetainsItsOwnScreenshotAfterCaptureEviction() {
        val s=DesignStore(); val a=s.submit("one",payload(s).toString()); val old=s.inbox.value.single().image
        val b=s.submit("one",revision(s,a,"next").toString()); repeat(5) { payload(s,"temp$it") }
        assertSame(old,s.inbox.value.first { it.revisionId == a.getString("revisionId") }.image)
        assertNotSame(old,s.inbox.value.first { it.revisionId == b.getString("revisionId") }.image)
        assertTrue(s.respond(a.getString("designId"),a.getString("revisionId"),"NEEDS_CHANGES","title","move"))
        assertEquals("title",review(s,a)!!.getJSONObject("feedback").getString("regionId"))
        assertEquals("PENDING",review(s,b)!!.getString("status"))
    }
    private fun comparison(p:JSONObject):JSONObject {
        val r=p.getJSONArray("regions").getJSONObject(0)
        val original=JSONObject()
        for (key in listOf("x","y","width","height")) original.put(key,r.remove(key))
        r.put("originalRect",original)
            .put("proposedRect",JSONObject("""{"x":12,"y":24,"width":320,"height":56,"cornerRadius":8}"""))
            .put("summary","Move and resize").put("description","Move down.\nLeave more space on the right.")
        return p.put("schemaVersion",2)
    }
    @Test fun comparisonIsExplicitAndLegacyRemainsSingleFrame() {
        val s=DesignStore()
        val legacy=s.submit("one",payload(s).toString())
        val newer=s.submit("one",comparison(revision(s,legacy,"v2")).toString())
        val (v2,v1)=s.inbox.value
        assertEquals(1,review(s,legacy)!!.getInt("schemaVersion"))
        assertNull(v1.regions.single().proposedRect)
        assertEquals(2,newer.getInt("schemaVersion"))
        assertEquals(DesignRect(0,0,360,60),v2.regions.single().originalRect)
        assertEquals(DesignRect(12,24,320,56,8),v2.regions.single().proposedRect)
        assertTrue(v2.regions.single().description!!.contains('\n'))
    }
    @Test fun comparisonRejectsAmbiguousOrInvalidGeometry() {
        val s=DesignStore()
        fun invalid(change:(JSONObject,JSONObject)->Unit) {
            val p=comparison(payload(s)); change(p,p.getJSONArray("regions").getJSONObject(0))
            reject { s.submit("one",p.toString()) }
        }
        invalid { _,r -> r.remove("proposedRect") }
        invalid { _,r -> r.put("x",0) }
        invalid { _,r -> r.remove("description") }
        invalid { _,r -> r.getJSONObject("originalRect").put("width",361) }
        invalid { _,r -> r.getJSONObject("proposedRect").put("x",41) }
        invalid { _,r -> r.getJSONObject("proposedRect").put("height",0) }
        invalid { _,r -> r.getJSONObject("proposedRect").put("y",12.5) }
        invalid { _,r -> r.getJSONObject("proposedRect").put("cornerRadius",29) }
        invalid { p,_ -> p.put("schemaVersion",3) }
        invalid { p,_ -> p.remove("schemaVersion") }
        assertTrue(s.inbox.value.isEmpty())
    }
    @Test fun identicalBoundsAndLaterRevisionRetainTheirOwnFramesAndFeedback() {
        val s=DesignStore(); val p=comparison(payload(s)); val r=p.getJSONArray("regions").getJSONObject(0)
        r.put("proposedRect",JSONObject(r.getJSONObject("originalRect").toString()))
        val a=s.submit("one",p.toString()); val before=s.inbox.value.single()
        val b=s.submit("one",comparison(revision(s,a,"v2")).toString())
        repeat(5) { payload(s,"evict$it") }
        val (v2,v1)=s.inbox.value
        assertSame(before.image,v1.image); assertNotSame(v2.image,v1.image)
        assertEquals(v1.regions.single().originalRect,v1.regions.single().proposedRect)
        assertNotEquals(v1.regions.single().proposedRect,v2.regions.single().proposedRect)
        assertTrue(s.respond(v1.id,v1.revisionId,"NEEDS_CHANGES","title","Refine"))
        assertEquals("title",review(s,a)!!.getJSONObject("feedback").getString("regionId"))
        assertEquals("PENDING",review(s,b)!!.getString("status"))
    }

}
