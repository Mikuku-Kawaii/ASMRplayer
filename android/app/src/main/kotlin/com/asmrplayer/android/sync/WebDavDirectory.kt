package com.asmrplayer.android.sync

import android.util.Xml
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URL
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser

internal const val DAV_SHARED_FILE = "asmr-player-sync-v1.json"

internal fun InputStream.readDavBytes(limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val count = read(buf)
        if (count < 0) break
        require(output.size() + count <= limit) { "WebDAV 响应过大" }
        output.write(buf, 0, count)
    }
    return output.toByteArray()
}

// HttpsURLConnection does not support PROPFIND. Never follow a redirect or
// send credentials to an href supplied by a directory listing.
internal object WebDavDirectory {
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS).callTimeout(45, TimeUnit.SECONDS).build()
    }

    class Folder(val url: URL, val createIfMissing: Boolean = true)

    // Saved accounts contain the original shared file URL, including older root bindings.
    fun folder(file: URL): Folder {
        val parent = URL(file, ".")
        val explicit = parent.path.trimEnd('/').substringAfterLast('/').equals("ASMRplayer", true)
        return Folder(if (explicit) parent else URL(parent, "ASMRplayer/"))
    }

    fun failure(code: Int, action: String) = when (code) {
        401 -> "WebDAV 认证失败（HTTP 401），请检查 WebDAV 用户名和密码或应用密码"
        else -> "WebDAV ${action}失败（HTTP $code），请检查同步文件夹和读写权限"
    }

    fun create(url: URL, authorization: String, calls: Call.Factory = client) {
        val request = Request.Builder().url(url).header("Authorization", authorization).method("MKCOL", null).build()
        calls.newCall(request).execute().use { response ->
            // A concurrent device might have just created the folder. Recheck before writing.
            check(response.code in setOf(200, 201, 204, 405, 409)) { failure(response.code, "创建 ASMRplayer 文件夹") }
        }
    }

    // null specifically means the server does not implement directory listing.
    fun list(folder: Folder, authorization: String, calls: Call.Factory = client): Set<String>? {
        val body = """<propfind xmlns="DAV:"><prop><resourcetype/></prop></propfind>"""
        val request = Request.Builder().url(folder.url).header("Authorization", authorization)
            .header("Depth", "1").header("Cache-Control", "no-cache")
            .method("PROPFIND", body.toRequestBody("application/xml; charset=utf-8".toMediaType()))
            .build()
        fun read(response: okhttp3.Response): Set<String> {
            check(response.code == 207) { failure(response.code, "目录读取") }
            return parse(requireNotNull(response.body).byteStream().readDavBytes(4 * 1024 * 1024))
        }
        calls.newCall(request).execute().use { response ->
            when (response.code) {
                405, 501 -> return null
                404 -> if (!folder.createIfMissing) return emptySet()
                else -> return read(response)
            }
        }
        create(folder.url, authorization, calls)
        return calls.newCall(request).execute().use { read(it) }
    }

    fun parse(xml: ByteArray): Set<String> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(xml.inputStream(), null)
        val names = sortedSetOf<String>()
        var count = 0
        var href: String? = null
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG) {
                when {
                    parser.depth == 1 -> check(parser.name == "multistatus" && parser.namespace == "DAV:") { "WebDAV 目录格式无效" }
                    parser.depth == 2 && parser.name == "response" -> href = null
                    parser.depth == 3 && parser.name == "href" -> href = parser.nextText().trim()
                    parser.name == "status" -> {
                        val status = parser.nextText().trim().split(Regex("\\s+"), limit = 3)
                        check(status.getOrNull(1) == "200") { "WebDAV 目录读取不完整" }
                    }
                }
            } else if (parser.eventType == XmlPullParser.END_TAG && parser.depth == 2 && parser.name == "response") {
                check(!href.isNullOrEmpty()) { "WebDAV 目录缺少文件名" }
                val name = href.substringAfterLast('/')
                if (name == DAV_SHARED_FILE || snapshot.matches(name)) names += name
                count++
            }
        }
        check(count > 0) { "WebDAV 目录读取不完整" }
        return names
    }
}
