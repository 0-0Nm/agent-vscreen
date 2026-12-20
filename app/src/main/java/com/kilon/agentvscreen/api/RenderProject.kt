package com.kilon.agentvscreen.api

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/** One bounded in-memory project. No disk extraction, directory grants or URL fallback. */
internal class RenderProject private constructor(val files:Map<String,ByteArray>) {
    val html=files.getValue("index.html").decodeToString(throwOnInvalidSequence=true).also { require(it.isNotBlank()) }
    companion object {
        val mime=mapOf("html" to "text/html","css" to "text/css","js" to "application/javascript","svg" to "image/svg+xml","png" to "image/png","jpg" to "image/jpeg","jpeg" to "image/jpeg","webp" to "image/webp","woff2" to "font/woff2")
        private fun checkName(n:String){
            require(n.length in 1..160 && n.split('/').all{it.isNotEmpty() && it!="." && it!=".."})
            require(n.none { it.isISOControl() || it in "\\:%?#" })
        }
        private fun valid(n:String){checkName(n);require(n.substringAfterLast('.') in mime)}
        fun text(src:String):RenderProject {
            require(src.length<=RenderPolicy.LIMIT)
            val j=JSONObject(src);require(j.length() in 1..64)
            var size=0
            val m=linkedMapOf<String,ByteArray>()
            for(n in j.keys()){
                valid(n);require(n.substringAfterLast('.') in setOf("html","js","css","svg"))
                val b=(j.get(n) as String).toByteArray();size+=b.size;require(size<=RenderPolicy.LIMIT);m[n]=b
            }
            return RenderProject(m)
        }
        fun encoded(s:String):RenderProject {
            require(s.length in 4..2796204)
            val b=java.util.Base64.getDecoder().decode(s)
            require(b.size<=2097152)
            return zip(b)
        }
        fun zip(raw:ByteArray):RenderProject {
            require(raw.size<=RenderPolicy.LIMIT)
            val m=linkedMapOf<String,ByteArray>();var total=0;var entries=0
            ZipInputStream(ByteArrayInputStream(raw)).use { z ->
                val buf=ByteArray(16384)
                while(true){
                    val entry=z.nextEntry ?: break
                    require(++entries<=96)
                    val name=entry.name
                    if(entry.isDirectory){checkName(name.removeSuffix("/"));require(z.read()==-1);continue}
                    valid(name);require(name !in m && m.size<64)
                    val out=ByteArrayOutputStream()
                    while(true){val k=z.read(buf);if(k<0)break;total+=k;require(total<=RenderPolicy.LIMIT);out.write(buf,0,k)}
                    m[name]=out.toByteArray()
                }
            }
            return RenderProject(m)
        }
    }
}
