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
}
