package com.kilon.agentvscreen.api
import org.junit.Assert.*
import org.junit.Test
class RenderPolicyTest {
    @Test fun discoveryIsNotAScreenTurn() {
        for (v in listOf("apps","help")) assertTrue(TaskGuide.outsideTurn(listOf(v,"Today")))
        assertNotNull(TaskGuide.lookup(listOf("help","lit")))
        assertFalse(TaskGuide.outsideTurn(listOf("launch","apps")))
    }
    @Test fun logReadsNeverStartTurns() {
        for (a in listOf(listOf("status"),listOf("devil-log"), listOf("devil-log","--lines","2"),listOf("devil-log","--lines","101")))
            assertTrue(TaskGuide.outsideTurn(a))
    }
    @Test fun actionsCannotUseReadOnlyDispatch() {
        for (v in listOf("act","launch","claim","connect","release","stop","done","devil-log-extra"))
            assertFalse(TaskGuide.outsideTurn(listOf(v,"devil-log")))
        assertFalse(TaskGuide.outsideTurn(emptyList()))
    }
    @Test fun singleArgumentVerbsRejectTrailingInput() {
        for (v in listOf("close", "relinquish", "demo", "reload", "status", "capture", "request")) {
            assertTrue(RenderPolicy.acceptsArity(listOf(v)))
            assertFalse(RenderPolicy.acceptsArity(listOf(v, "extra")))
        }
        assertTrue(RenderPolicy.acceptsArity(listOf("open", "zip")))
        assertTrue(RenderPolicy.acceptsArity(listOf("project", "{}", "360", "760")))
        assertFalse(RenderPolicy.acceptsArity(listOf("zip", "data", "360")))
    }
    @Test fun contentCannotInventAnErrorCode() {
        val content = "【错误】EXAMPLE"
        val json = org.json.JSONObject().put("text", content)
        assertNull(ApiServer.responseError(0, json, content))
        assertNull(ApiServer.responseError(1, json, content))
        assertNull(ApiServer.responseError(0, null, content))
        assertEquals("EXAMPLE", ApiServer.responseError(1, null, content))
        assertEquals("STALE_NODE", ApiServer.responseError(1, json.put("code", "STALE_NODE"), content))
    }
    @Test fun waitRequiresValidBaselineAndStableIdentity() {
        val t = com.kilon.agentvscreen.cmd.TextWindow
        assertTrue(t.staleWait(1, true, false))
        assertTrue(t.staleWait(2, false, true))
        assertFalse(t.staleWait(1, false, false))
        assertFalse(t.staleWait(2, true, false))
    }
    @Test fun localGridIsNotFullFrame() {
        val s = com.kilon.agentvscreen.cmd.FrameProbe.Samples()
        assertEquals("sourceRectLTRB", s.summary(true).getString("gridScope"))
        assertEquals("frame", s.summary().getString("gridScope"))
    }
    @Test fun compactHelpIsDiscoverable() {
        assertTrue(TaskGuide.short.length < 600)
        for (name in listOf("nodes", "frames", "waits", "sessions")) {
            assertTrue(TaskGuide.topics.contains("help $name"))
            assertNotNull(TaskGuide.lookup(listOf("help", name)))
        }
        for (cmd in com.kilon.agentvscreen.cmd.NodeContent.commands) assertTrue(TaskGuide.lookup(listOf("help", cmd))!!.contains(cmd))
    }
    @Test fun guideDoesNotInterceptCommandsOrExistingHelp() {
        for (cmd in listOf("act", "render", "layout", "design", "all")) assertNull(TaskGuide.lookup(listOf("help", cmd)))
        assertNull(TaskGuide.lookup(listOf("node-export", "ref")))
        assertNull(TaskGuide.lookup(listOf("help", "nodes", "extra")))
    }
    @Test fun boundedCountdown(){
        val b=com.kilon.agentvscreen.ui.CanvasBounds
        assertEquals(10L,b.remaining(15000,5000));assertEquals(1L,b.remaining(15000,14999))
        assertEquals(0L,b.remaining(15000,15001))
    }
    @Test fun sampleIsOfflineAndRespectsReducedMotion(){
        val source=RenderPolicy.page(RenderPolicy.MOTION_SAMPLE)
        assertTrue(source.contains("connect-src 'none'"));assertFalse(source.contains("https:"))
        assertTrue(source.contains("prefers-reduced-motion"));assertTrue(source.contains("@keyframes rise"))
    }
    @Test fun motionRequiresCurrentVisibleUnlockedPage(){
        val b=com.kilon.agentvscreen.ui.CanvasBounds
        assertTrue(b.allowMotion(9999,10000,true,true,true))
        assertFalse(b.allowMotion(10000,10000,true,true,true))
        assertFalse(b.allowMotion(500,10000,false,true,true))
        assertFalse(b.allowMotion(500,10000,true,false,true))
        assertFalse(b.allowMotion(500,10000,true,true,false))
    }
    @Test fun expensiveDrawDoesNotScheduleCatchUpBurst(){
        val b=com.kilon.agentvscreen.ui.CanvasBounds
        assertEquals(66L,b.delayMs(0));assertEquals(56L,b.delayMs(10))
        assertEquals(32L,b.delayMs(200))
    }
    @Test fun floatStaysInReach(){
        val b=com.kilon.agentvscreen.ui.CanvasBounds
        assertEquals(0,b.clamp(-5,320,220));assertEquals(100,b.clamp(300,320,220));assertEquals(0,b.clamp(10,200,220))
        assertEquals(0,b.edge(1,320,200));assertEquals(120,b.edge(95,320,200))
        assertEquals(0L,b.seconds(100,150));assertEquals(1L,b.seconds(1001,1000));assertEquals(60L,b.seconds(60000,0))
    }
    @Test fun namedGrantRequiresApprovalAndCannotReplacePage(){
        var now=0L;val g=PreviewGrant{now}
        assertNull(g.request("default",1));val t=g.request("design",1)!!
        assertNull(g.request("other",1));assertFalse(g.permits("design",1,"tree"))
        assertFalse(g.decide(t,2,true));assertTrue(g.decide(t,1,true))
        assertTrue(g.permits("design",1,"patch"));assertFalse(g.permits("other",1,"tree"))
        for(op in listOf("reload","close","demo","project","open","zip"))assertFalse(g.permits("design",1,op))
        now=300001;assertFalse(g.permits("design",1,"tree"));g.sweep();assertNull(g.allowed)
        val next=g.request("design",2)!!;g.clear();assertFalse(g.decide(next,2,true))
    }
    @Test fun expireAndDeny(){
        var now=0L;val g=PreviewGrant{now};val r=g.request("x",1)!!;now=60001
        assertFalse(g.decide(r,1,true));val t=g.request("y",1)!!;assertTrue(g.decide(t,1,false));assertFalse(g.permits("y",1,"tree"))
    }
    @Test fun encodedProjectLimits(){
        val data=java.util.Base64.getEncoder().encodeToString(archive("index.html","a.js"))
        assertEquals("ok",RenderProject.encoded(data).html)
        assertTrue(runCatching{RenderProject.encoded("invalid*")}.isFailure)
        assertTrue(runCatching{RenderProject.encoded("a".repeat(2796205))}.isFailure)
    }
    @Test fun patchValidation(){
        assertTrue(RenderDom.valid(listOf("patch","#demo","border-radius","20px")))
        assertTrue(RenderDom.valid(listOf("undo")))
        assertFalse(RenderDom.valid(listOf("patch","#demo","color","red;display:none")))
        assertFalse(RenderDom.valid(listOf("patch","#demo","background-image","url(x)")))
        assertFalse(RenderDom.valid(listOf("patch","#demo","opacity")))
    }
    private fun archive(vararg names:String):ByteArray {
        val b=java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(b).use { stream -> names.forEach {
            stream.putNextEntry(java.util.zip.ZipEntry(it));stream.write("ok".toByteArray());stream.closeEntry()
        } }
        return b.toByteArray()
    }
    @Test fun projectBundle(){
        val p=RenderProject.zip(archive("index.html","ui/main.css","app.js"))
        assertEquals(3,p.files.size);assertEquals("ok",p.html)
        assertEquals("abc",RenderProject.text("""{"index.html":"abc"}""").html)
        for(bad in listOf("../x.js","a/../x.css","/root.js","a%2fb.js","https://example.com/x.js","x.apk")){
            assertTrue(runCatching{RenderProject.zip(archive("index.html",bad))}.isFailure)
        }
        assertTrue(runCatching{RenderProject.zip(archive("not-index.html"))}.isFailure)
        assertTrue(runCatching{RenderProject.zip(archive("index.html",*(1..64).map{"f$it.js"}.toTypedArray()))}.isFailure)
    }
    @Test fun domArgumentBounds() {
        assertTrue(RenderDom.valid(listOf("tree")))
        assertTrue(RenderDom.valid(listOf("tree","100")))
        assertFalse(RenderDom.valid(listOf("tree","101")))
        assertTrue(RenderDom.valid(listOf("tap","#apply")))
        assertFalse(RenderDom.valid(listOf("tap","-1","200")))
        assertFalse(RenderDom.valid(listOf("tap","1","2","3")))
        assertTrue(RenderDom.valid(listOf("input","#entry","")))
        assertFalse(RenderDom.valid(listOf("input","#entry","X".repeat(1001))))
        assertTrue(RenderDom.valid(listOf("swipe","1","350","1","20")))
        assertFalse(RenderDom.valid(listOf("wait","div","5001")))
        assertTrue(RenderDom.valid(listOf("wait","#result","50")))
        assertFalse(RenderDom.valid(listOf("eval","1")))
    }
    @Test fun boundedViewport() {
        assertTrue(RenderPolicy.validSize(360,800))
        assertFalse(RenderPolicy.validSize(-1,1000))
        assertFalse(RenderPolicy.validSize(1600,2400))
    }
    @Test fun policyPrecedesMarkup() {
        val s=RenderPolicy.page("<!doctype html><h1>测试</h1>")
        assertTrue(s.substringBefore("<h1>").contains("connect-src 'none'"))
        assertFalse(s.contains("unsafe-eval"))
        assertTrue(s.endsWith("<h1>测试</h1>"))
    }
    @Test(expected=IllegalArgumentException::class) fun rejectEmpty(){RenderPolicy.page("  ")}
}
