package com.asmrplayer.android.sync

import androidx.test.platform.app.InstrumentationRegistry
import java.net.URL
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class MultiStorageTest {
    private val context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val device = "783f3c16-62be-420d-bcc4-41297873fb20"
    private val name = "asmr-sync-v1-$device.json"
    private val key = "work|" + "a".repeat(64) + "|"

    @Test fun webDavResetProtectsPeersSharedFilesAndCollections() {
        val root = "https://files.example.test/dav/"
        val peer = "asmr-sync-v1-ff11994d-3d81-49e1-9ae0-fab40460f33e.json"
        val account = JSONObject().put("file", root + DAV_SHARED_FILE)
            .put("username", "fixture").put("password", "fixture").toString()
        val calls = mutableListOf<String>()
        var listed: Set<String>? = null
        var content = "<html>Collection</html>"
        var status = 204
        val dav = WebDavProvider(context, { folder, _ ->
            assertFalse(folder.createIfMissing)
            listed
        }, { _, _ -> error("unexpected MKCOL") }) { url ->
            assertEquals(root + "ASMRplayer/" + name, url.toString())
            object : javax.net.ssl.HttpsURLConnection(url) {
                override fun usingProxy() = false
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun getCipherSuite() = "fixture"
                override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
                override fun getServerCertificates() = emptyArray<java.security.cert.Certificate>()
                override fun getInputStream() = content.byteInputStream()
                override fun getHeaderField(field: String) = if (field == "ETag") "\"rev\"" else null
                override fun getResponseCode(): Int {
                    calls += requestMethod
                    assertFalse(instanceFollowRedirects)
                    if (requestMethod == "GET") return 200
                    assertEquals("DELETE", requestMethod)
                    assertEquals("\"rev\"", getRequestProperty("If-Match"))
                    return status
                }
            }
        }
        assertTrue(runCatching { dav.deleteDeviceFile(account, device) }.exceptionOrNull() is SharedWebDavFile)
        listed = setOf(peer, DAV_SHARED_FILE)
        dav.deleteDeviceFile(account, device)
        assertTrue(calls.isEmpty())
        listed = setOf(peer, DAV_SHARED_FILE, name)
        assertTrue(runCatching { dav.deleteDeviceFile(account, "../invalid") }.isFailure)
        assertTrue(runCatching { dav.deleteDeviceFile(account, device) }.isFailure)
        assertEquals(listOf("GET"), calls)
        content = remote().toString()
        calls.clear()
        dav.deleteDeviceFile(account, device)
        assertEquals(listOf("GET", "DELETE"), calls)
        status = 412
        assertTrue(runCatching { dav.deleteDeviceFile(account, device) }.isFailure)
    }

    @Test fun gistAndOneDriveDeleteOnlyMatchingPrivateAppFiles() {
        val gist = "https://api.github.com/gists"
        val drive = "https://graph.microsoft.com/v1.0/me/drive"
        val mutations = mutableListOf<String>()
        val http = object : StorageTransport {
            override fun request(url: String, token: String?, method: String, body: String?, limit: Int): String {
                assertEquals("fixture", token)
                if (method != "GET") {
                    mutations += "$method $url"
                    if (method == "PATCH") {
                        val update = JSONObject(requireNotNull(body)).getJSONObject("files")
                        assertEquals(setOf(name), update.keys().asSequence().toSet())
                        assertTrue(update.isNull(name))
                    }
                    return ""
                }
                fun item(id: String) = JSONObject().put("id", id).put("public", false)
                    .put("description", "ASMR Player sync v1")
                return when (url) {
                    "$gist?per_page=100&page=1" -> JSONArray().put(item("aa")).put(item("bb"))
                        .put(item("cc")).put(item("dd").put("public", true)).toString()
                    "$gist/aa" -> item("aa").put("files", JSONObject().put(name, JSONObject())).toString()
                    "$gist/bb" -> item("bb").put("files", JSONObject().put(name, JSONObject()).put("extra.md", JSONObject())).toString()
                    "$gist/cc" -> item("cc").put("files", JSONObject().put("other.json", JSONObject())).toString()
                    "$drive/special/approot" -> "{}"
                    "$drive/special/approot/children" -> """{"value":[{"name":"other.json","file":{},"id":"peer"},{"name":"$name","file":{},"id":"own!123"}]}"""
                    else -> error(url)
                }
            }
        }
        GitHubGistProvider(context, http).deleteDeviceFile("fixture", device)
        OneDriveProvider(context, http).deleteDeviceFile("fixture", device)
        assertEquals(listOf("DELETE $gist/aa", "PATCH $gist/bb", "DELETE $drive/items/own!123"), mutations)
    }

    private fun remote(): JSONObject {
        val journal = JSONObject().put("doc", SyncProtocol.empty()).put("device", "pc")
        SyncProtocol.edit(journal, key, true)
        return journal.getJSONObject("doc")
    }

    @Test fun webDavCreatesOnlyMissingAppFolderAndConfirmsAccess() {
        val root = "https://files.example.test/dav/"
        val target = root + "ASMRplayer/"
        val xml = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/ASMRplayer/</D:href></D:response></D:multistatus>"""
        val calls = mutableListOf<String>()
        fun list(base: String, vararg codes: Int): Result<Set<String>> {
            calls.clear()
            val folder = WebDavDirectory.folder(URL(base + DAV_SHARED_FILE))
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                assertEquals(if (base.endsWith("/ASMRplayer/")) base else base + "ASMRplayer/", request.url.toString())
                assertEquals("Basic YTpi", request.header("Authorization"))
                calls += request.method
                if (request.method == "PROPFIND") assertEquals("1", request.header("Depth"))
                else assertNull(request.body)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(codes[calls.lastIndex]).message("fixture").body(xml.toResponseBody()).build()
            }.build()
            return runCatching { requireNotNull(WebDavDirectory.list(folder, "Basic YTpi", client)) }
        }
        for (code in listOf(201, 405, 409)) {
            assertTrue(list(root, 404, code, 207).getOrThrow().isEmpty())
            assertEquals(listOf("PROPFIND", "MKCOL", "PROPFIND"), calls)
        }
        assertTrue(list(root, 207).getOrThrow().isEmpty())
        assertEquals(listOf("PROPFIND"), calls)
        assertTrue(list(root, 401).exceptionOrNull()?.message.orEmpty().contains("用户名和密码或应用密码"))
        assertEquals(listOf("PROPFIND"), calls)
        for (base in listOf(root + "custom/", "https://nas.test:9000/", "https://cloud.test/storage/alice%20b/", target)) {
            assertTrue(list(base, 404, 201, 207).getOrThrow().isEmpty())
            assertEquals(listOf("PROPFIND", "MKCOL", "PROPFIND"), calls)
        }
        assertTrue(list(root, 404, 403).isFailure)
        assertEquals(listOf("PROPFIND", "MKCOL"), calls)
        assertTrue(list(root, 404, 405, 404).isFailure)
        assertEquals(listOf("PROPFIND", "MKCOL", "PROPFIND"), calls)
        assertTrue(list(root, 500).isFailure)
        assertEquals(listOf("PROPFIND"), calls)
    }

    @Test fun webDavUsesDeviceFilesAndReadsSharedJournalWithoutStrongEtag() {
        val peer = "asmr-sync-v1-2911994d-3d81-49e1-9ae0-fab40460f33e.json"
        val root = "https://files.example.test/dav/"
        val folder = root + "ASMRplayer/"
        val xml = """<D:multistatus xmlns:D="DAV:">
            <D:response><D:href>/dav/ASMRplayer/</D:href><D:propstat><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
            <D:response><D:href>/dav/ASMRplayer/$DAV_SHARED_FILE</D:href></D:response>
            <D:response><D:href>https://untrusted.invalid/$peer</D:href></D:response>
            <D:response><D:href>/dav/ASMRplayer/unrelated.txt</D:href></D:response>
        </D:multistatus>"""
        val calls = mutableListOf<String>()
        var putStatus = 201
        val dav = WebDavProvider(context, { resolved, auth ->
            assertEquals(folder, resolved.url.toString())
            assertTrue(resolved.createIfMissing)
            assertTrue(auth.startsWith("Basic "))
            WebDavDirectory.parse(xml.toByteArray())
        }) { url ->
            assertTrue(url.toString().startsWith(folder))
            val file = url.toString().removePrefix(folder)
            val output = java.io.ByteArrayOutputStream()
            object : javax.net.ssl.HttpsURLConnection(url) {
                override fun usingProxy() = false
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun getCipherSuite() = "fixture"
                override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
                override fun getServerCertificates() = emptyArray<java.security.cert.Certificate>()
                override fun getInputStream() = remote().toString().byteInputStream()
                override fun getOutputStream() = output
                override fun getHeaderField(name: String) = "W/\"weak\""
                override fun getResponseCode(): Int {
                    calls += "$requestMethod $file"
                    assertFalse(instanceFollowRedirects)
                    if (requestMethod == "PUT") {
                        assertEquals(name, file)
                        assertTrue(SyncProtocol.selected(JSONObject(output.toString("UTF-8"))).getBoolean(key))
                        return putStatus
                    }
                    return 200
                }
            }
        }
        val account = JSONObject().put("file", root + DAV_SHARED_FILE)
            .put("username", "fixture").put("password", "fixture").toString()
        dav.exchangeSyncData(account, device, SyncProtocol.empty())
        assertEquals(listOf("GET $DAV_SHARED_FILE", "GET $peer", "PUT $name"), calls)
        assertEquals(setOf(DAV_SHARED_FILE, peer), WebDavDirectory.parse(xml.replace("200 OK", "200").toByteArray()))
        assertTrue(runCatching { WebDavDirectory.parse(xml.replace("200 OK", "507 Insufficient Storage").toByteArray()) }.isFailure)
        assertTrue(runCatching { dav.uploadSyncData(account, "../bad", SyncProtocol.empty(), null) }.isFailure)
        putStatus = 207
        assertTrue(runCatching { dav.uploadSyncData(account, device, remote(), null) }.isFailure)
    }

    @Test fun webDavMigratesParentFilesOnlyWhenChildIsEmpty() {
        val root = "https://cloud.test/share/alice/"
        val target = root + "ASMRplayer/"
        val directories = mutableListOf<String>()
        val files = mutableListOf<String>()
        val dav = WebDavProvider(context, { folder, _ ->
            directories += folder.url.toString()
            if (folder.createIfMissing) emptySet() else setOf(DAV_SHARED_FILE, name)
        }) { url ->
            object : javax.net.ssl.HttpsURLConnection(url) {
                override fun usingProxy() = false
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun getCipherSuite() = "fixture"
                override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
                override fun getServerCertificates() = emptyArray<java.security.cert.Certificate>()
                override fun getInputStream() = remote().toString().byteInputStream()
                override fun getOutputStream() = java.io.ByteArrayOutputStream()
                override fun getHeaderField(name: String): String? = null
                override fun getResponseCode(): Int {
                    files += "$requestMethod $url"
                    return if (requestMethod == "PUT") 201 else 200
                }
            }
        }
        val account = JSONObject().put("file", root + DAV_SHARED_FILE)
            .put("username", "fixture").put("password", "fixture").toString()
        val doc = SyncProtocol.empty()
        dav.exchangeSyncData(account, device, doc)
        assertTrue(SyncProtocol.selected(doc).getBoolean(key))
        assertEquals(listOf(target, root), directories)
        assertEquals(listOf("GET $root$DAV_SHARED_FILE", "GET $root$name", "PUT $target$name"), files)
    }

    @Test fun webDavLoginChecksTheFolderWithoutReadingEverySnapshot() {
        assumeTrue(context.packageName.endsWith(".drivetest"))
        var listings = 0
        val folder = "https://files.example.test/dav/fixtures/"
        val dav = WebDavProvider(context, { resolved, _ ->
            assertEquals(folder + "ASMRplayer/", resolved.url.toString())
            assertTrue(resolved.createIfMissing)
            listings++
            setOf(DAV_SHARED_FILE, name)
        }) { error("登录阶段不应重复下载快照") }
        try {
            dav.login(LoginInput.WebDav(folder, "fixture", "fixture"))
            assertEquals(1, listings)
            assertEquals(folder + DAV_SHARED_FILE, JSONObject(dav.accessToken()).getString("file"))
        } finally { dav.logout() }
    }

    @Test fun webDavMergesAgainAfterAConcurrentCreate() {
        assumeTrue(context.packageName.endsWith(".drivetest"))
        val replies = ArrayDeque(listOf(404, 404, 412, 200, 204))
        val writes = mutableListOf<String>()
        val dav = WebDavProvider(context, listFiles = { _, _ -> null }) { url ->
            assertEquals("https://example.invalid/dav/ASMRplayer/asmr-player-sync-v1.json", url.toString())
            val result = replies.removeFirst()
            val output = java.io.ByteArrayOutputStream()
            object : javax.net.ssl.HttpsURLConnection(url) {
                override fun usingProxy() = false
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun getCipherSuite() = "fixture"
                override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
                override fun getServerCertificates() = emptyArray<java.security.cert.Certificate>()
                override fun getInputStream() = remote().toString().byteInputStream()
                override fun getOutputStream() = output
                override fun getHeaderField(name:String) = if (name=="ETag") "\"changed\"" else null
                override fun getResponseCode():Int {
                    assertFalse(instanceFollowRedirects)
                    assertTrue(getRequestProperty("Authorization").startsWith("Basic "))
                    if(requestMethod=="PUT"){
                        writes.add(getRequestProperty("If-None-Match") ?: getRequestProperty("If-Match"))
                        if(result==204) assertTrue(SyncProtocol.selected(JSONObject(output.toString("UTF-8"))).getBoolean(key))
                    }
                    return result
                }
            }
        }
        try {
            dav.login(LoginInput.WebDav("https://example.invalid/dav/ASMRplayer","user","fixture-password"))
            val merged=SyncProtocol.empty()
            dav.exchangeSyncData(dav.accessToken(),device,merged)
            assertTrue(SyncProtocol.selected(merged).getBoolean(key))
            assertEquals(listOf("*","\"changed\""),writes)
            assertTrue(replies.isEmpty())
        } finally { dav.logout() }
    }

    @Test
    fun gist_binding_is_independent_and_only_the_secret_gist_is_updated() {
        assumeTrue(context.packageName.endsWith(".drivetest"))
        val written = mutableListOf<String>()
        val mock =
            object : StorageTransport {
                override fun request(
                    url: String,
                    token: String?,
                    method: String,
                    body: String?,
                    limit: Int,
                ): String {
                    assertEquals("fixture-token", token)
                    val description = "ASMR Player sync v1"
                    return when {
                        url.endsWith("/user") -> "{}"
                        method == "POST" -> {
                            val created = JSONObject(body!!)
                            assertFalse(created.getBoolean("public"))
                            assertEquals(description, created.getString("description"))
                            written.add(method)
                            "{}"
                        }
                        url.contains("/gists?") ->
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("description", description)
                                        .put("public", true)
                                        .put("id", "bb")
                                )
                                .put(
                                    JSONObject()
                                        .put("description", description)
                                        .put("public", false)
                                        .put("id", "aa")
                                )
                                .toString()
                        url.endsWith("/gists/aa") && method == "GET" ->
                            JSONObject()
                                .put("public", false)
                                .put("description", description)
                                .put(
                                    "files",
                                    JSONObject()
                                        .put(name, JSONObject().put("content", remote().toString())),
                                )
                                .toString()
                        url.endsWith("/gists/aa") && method == "PATCH" -> {
                            val stored =
                                JSONObject(
                                    JSONObject(body!!)
                                        .getJSONObject("files")
                                        .getJSONObject(name)
                                        .getString("content")
                                )
                            assertTrue(SyncProtocol.selected(stored).getBoolean(key))
                            written.add(method)
                            "{}"
                        }
                        else -> error("Unexpected Gist operation")
                    }
                }
            }
        val gist = GitHubGistProvider(context, mock)
        try {
            gist.login(LoginInput.Token("fixture-token"))
            val restored = GitHubGistProvider(context, mock)
            val token = restored.accessToken()
            assertEquals("fixture-token", token)
            assertFalse(OneDriveProvider(context).getStatus().connected)
            val merged = SyncProtocol.empty()
            restored.uploadSyncData(token, device, merged, null)
            val own = restored.downloadSyncData(token, device, merged)
            assertEquals("aa", own)
            restored.uploadSyncData(token, device, merged, own)
            assertEquals(listOf("POST", "PATCH"), written)
        } finally {
            gist.logout()
        }
        assertFalse(gist.getStatus().connected)
    }

    @Test
    fun onedrive_download_does_not_forward_bearer_and_put_targets_the_app_folder() {
        val root = "https://graph.microsoft.com/v1.0/me/drive/special/approot"
        var uploaded = false
        val mock =
            object : StorageTransport {
                override fun request(
                    url: String,
                    token: String?,
                    method: String,
                    body: String?,
                    limit: Int,
                ): String {
                    if (url == "https://download.example/signed") {
                        assertNull(token)
                        return remote().toString()
                    }
                    assertEquals("fixture-access", token)
                    return when (url) {
                        root -> "{}"
                        "$root/children" ->
                            JSONObject()
                                .put("value", JSONArray())
                                .put("@odata.nextLink", "$root/children?page=2")
                                .toString()
                        "$root/children?page=2" ->
                            JSONObject()
                                .put(
                                    "value",
                                    JSONArray()
                                        .put(
                                            JSONObject()
                                                .put("name", name)
                                                .put("file", JSONObject())
                                                .put(
                                                    "@microsoft.graph.downloadUrl",
                                                    "https://download.example/signed",
                                                )
                                        ),
                                )
                                .toString()
                        "$root:/$name:/content" -> {
                            assertEquals("PUT", method)
                            assertTrue(SyncProtocol.selected(JSONObject(body!!)).getBoolean(key))
                            uploaded = true
                            "{}"
                        }
                        else -> error("Unexpected Graph operation")
                    }
                }
            }
        val provider = OneDriveProvider(context, mock)
        val merged = SyncProtocol.empty()
        provider.downloadSyncData("fixture-access", device, merged)
        provider.uploadSyncData("fixture-access", device, merged, null)
        assertTrue(uploaded)
        assertTrue(StorageOAuth.oneDrive.acceptsScope("Files.ReadWrite.AppFolder"))
        assertFalse(StorageOAuth.oneDrive.acceptsScope("Files.ReadWrite.AppFolder User.Read"))
    }
}
