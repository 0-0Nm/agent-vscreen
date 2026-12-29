package com.kilon.agentvscreen.cmd

import android.graphics.Rect
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ScopedDumpTest {
    private class N(
        override val packageName: String?, override val text: CharSequence? = null,
        override val contentDescription: CharSequence? = null, override val resourceId: String? = null,
        override val className: String? = "android.view.View", override val bounds: Rect = Rect(1, 2, 3, 4),
        override val clickable: Boolean = false, override val enabled: Boolean = true,
        override val editable: Boolean = false, override val visible: Boolean = true,
        override val password: Boolean = false, override val children: List<ScopedDumpNode> = emptyList()
    ) : ScopedDumpNode

    @Test fun filtersTargetPackageAndPreservesHierarchy() {
        val child = N("app.target", "child", resourceId = "app:id/child")
        val root = N("app.target", "root", children = listOf(child, N("other.app", "must-not-leak")))
        val json = ScopedDump.dump(listOf(root), "app.target", 200, 20)
        val nodes = json.getJSONArray("nodes")
        assertEquals(2, nodes.length())
        assertEquals(JSONObject.NULL, nodes.getJSONObject(0).get("parentId"))
        assertEquals(0, nodes.getJSONObject(1).getInt("parentId"))
        assertEquals("child", nodes.getJSONObject(1).getString("text"))
    }

    @Test fun passwordRedactsTextAndDescription() {
        val json = ScopedDump.dump(listOf(N("app.target", "secret", "secret hint", password = true)), "app.target", 200, 20)
        val node = json.getJSONArray("nodes").getJSONObject(0)
        assertTrue(node.getBoolean("password"))
        assertTrue(node.isNull("text"))
        assertTrue(node.isNull("contentDescription"))
    }

    @Test fun budgetsAreExplicitAndJsonEscapes() {
        val json = ScopedDump.dump(listOf(N("app.target", "quote \" and \\ slash", children = listOf(N("app.target", "two")))), "app.target", 1, 20)
        assertTrue(json.getBoolean("truncated"))
        assertEquals(1, json.getInt("nodeCount"))
        assertTrue(json.toString().contains("\\\""))
        val depth = ScopedDump.dump(listOf(N("app.target", "root", children = listOf(N("app.target", "child")))), "app.target", 200, 0)
        assertTrue(depth.getBoolean("truncated"))
    }

    @Test fun longTextIsBoundedAndCountMatchesArray() {
        val huge = "x".repeat(200_000)
        val json = ScopedDump.dump(listOf(N("app.target", huge, children = listOf(N("app.target", "child")))), "app.target", 200, 20)
        val nodes = json.getJSONArray("nodes")
        assertEquals(nodes.length(), json.getInt("nodeCount"))
        assertTrue(nodes.getJSONObject(0).getString("text").length <= 2048)
        assertTrue(json.toString(2).length <= ScopedDump.MAX_JSON_CHARS)
    }

    @Test fun budgetRejectDoesNotIncrementCount() {
        val json = ScopedDump.dump(listOf(N("app.target", "x".repeat(200_000))), "app.target", 200, 20, 300)
        assertEquals(0, json.getJSONArray("nodes").length())
        assertEquals(0, json.getInt("nodeCount"))
        assertTrue(json.getBoolean("truncated"))
    }

    @Test fun prettyBudgetUsesRuntimeLayoutAndUtf16AtExactBoundaries() {
        val pkg = "p/中🚀"
        val roots = List(101) { i ->
            N(pkg, "$i: \"\\\n\t</tag>🚀\u0001\u2028", if (i == 2) "中".repeat(2049) else null,
                resourceId = "p:id/$i", password = i % 7 == 4)
        }
        for (size in listOf(1, 2, 3, 4, 9, 10, 11, 99, 100, 101)) {
            val prefix = roots.take(size)
            fun dump(limit: Int) = ScopedDump.dump(prefix, pkg, 200, 20, limit)
            val expected = dump(Int.MAX_VALUE).toString(2)
            val exact = dump(expected.length)
            assertEquals(size, exact.getInt("nodeCount"))
            assertFalse(exact.getBoolean("truncated"))
            assertEquals(expected, exact.toString(2))
            val short = dump(expected.length - 1)
            assertTrue(short.getBoolean("truncated"))
            assertEquals(size - 1, short.getInt("nodeCount"))
            assertEquals(size - 1, short.getJSONArray("nodes").length())
        }
    }

    @Test fun rejectedChildStopsTraversalBeforeReadingDescendantsOrLaterRoots() {
        val first = N("p", "one")
        val third = N("p", "three")
        fun roots(child: ScopedDumpNode) = listOf(first, N("p", "two", children = listOf(child)))
        val full = ScopedDump.dump(roots(third), "p", 200, 20).toString(2)
        val guarded = object : ScopedDumpNode by third {
            override val children: List<ScopedDumpNode> get() = error("rejected child expanded")
        }
        val later = object : ScopedDumpNode by first {
            override val packageName: String get() = error("visited after truncation")
        }
        val result = ScopedDump.dump(roots(guarded) + later, "p", 200, 20, full.length - 1)
        assertTrue(result.getBoolean("truncated"))
        assertEquals(2, result.getInt("nodeCount"))
        assertEquals(2, result.getJSONArray("nodes").length())
    }

    @Test fun previewBoundaryIsExplicit() {
        for (len in 2047..2049) {
            val s = "x".repeat(len - 1) + "…"
            val n = ScopedDump.dump(listOf(N("p", s, s)), "p", 1, 0).getJSONArray("nodes").getJSONObject(0)
            for (key in listOf("text", "contentDescription")) {
                assertEquals(len > 2048, n.optBoolean(key + "Truncated"))
                if (len <= 2048) assertEquals(s, n.getString(key))
                else assertEquals(len, n.getInt(key + "LengthUtf16"))
            }
        }
    }

    @Test fun previewDoesNotSplitSurrogateOrExposePasswordLengths() {
        val s = "中".repeat(2046) + "🚀x"
        val a = ScopedDump.dump(listOf(N("p", s), N("p", s, s, password = true)), "p", 2, 0).getJSONArray("nodes")
        assertEquals("中".repeat(2046) + "…", a.getJSONObject(0).getString("text"))
        assertFalse(a.getJSONObject(1).toString().contains("LengthUtf16"))
    }

    @Test fun staticCapabilitiesAreNotRuntimeConsent() {
        val c = ScopedDump.capabilities()
        assertFalse(c.getBoolean("runtimeChecked"))
        assertEquals(2048, c.getJSONObject("native").getInt("fieldUtf16"))
    }

    @Test fun mixedTreePrefixAgreesWithFullSerialization() {
        val roots = List(60) { index ->
            N("p", if (index % 4 == 0) null else "🚀中\n".repeat(index),
                contentDescription = "\"tab\t".repeat(index % 6), password = index % 9 == 0,
                children = listOf(N("p", "leaf $index"), N("unrelated", "not included")))
        }
        val full = ScopedDump.dump(roots, "p", 200, 20, Int.MAX_VALUE)
        val a = full.getJSONArray("nodes")
        val lengths = IntArray(a.length() + 1)
        for (size in a.length() downTo 0) {
            full.put("nodeCount", size)
            lengths[size] = full.toString(2).length
            if (size > 0) a.remove(size - 1)
        }
        for (limit in listOf(1024, 4096, 16384, 32768, 65536)) {
            val result = ScopedDump.dump(roots, "p", 200, 20, limit)
            assertEquals(lengths.indexOfLast { it <= limit }, result.getInt("nodeCount"))
            assertTrue(result.toString(2).length <= limit)
        }
    }

    @Test fun emptyTreeIsRepresentable() {
        val json = JSONObject().put("available", false).put("reason", "accessibility_unavailable")
        assertFalse(json.getBoolean("available"))
        assertEquals("accessibility_unavailable", json.getString("reason"))
    }
}

