package com.asmrplayer.android.sync

import android.content.Context
import android.util.Base64
import com.asmrplayer.android.security.TokenCipher
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

internal class WebDavProvider(
    context: Context,
    private val listFiles: (WebDavDirectory.Folder, String) -> Set<String>? = { folder, auth -> WebDavDirectory.list(folder, auth) },
    private val createFolder: (URL, String) -> Unit = { url, auth -> WebDavDirectory.create(url, auth) },
    private val open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
) : SyncProvider {
    private val prefs = context.getSharedPreferences("webdav-sync-account", Context.MODE_PRIVATE)
    private val cipher = TokenCipher("asmr-webdav-sync-v1")

    override fun getStatus() = BindingStatus(true, prefs.contains("account"), prefs.getString("label", null))

    override fun login(input: LoginInput): String {
        val a = input as LoginInput.WebDav
        val base = runCatching { URI(a.url.trim()) }.getOrNull()
        require(
            base != null && base.scheme.equals("https", true) &&
                base.host != null &&
                base.userInfo == null &&
                base.query == null &&
                base.fragment == null
        ) {
            "请输入 HTTPS 文件夹地址，账号请单独填写"
        }
        require(a.username.isNotBlank() && ':' !in a.username && a.password.isNotEmpty()) {
            "请填写 WebDAV 用户名和密码"
        }
        val account =
            JSONObject()
                .put("file", base.toASCIIString().trimEnd('/') + "/" + DAV_SHARED_FILE)
                .put("username", a.username)
                .put("password", a.password)
        val file = URL(account.getString("file"))
        // The ensuing sync must read a fresh listing and merge every device.
        // Verify access now without downloading all of those snapshots twice.
        val folder = WebDavDirectory.folder(file)
        if (listFiles(folder, authorization(account)) == null) {
            sharedRevision(account, folder.url, SyncProtocol.empty())
        }
        val text = account.toString()
        check(prefs.edit().putString("account", cipher.encrypt(text, "webdav"))
            .putString("label", maskedAccount(a.username)).commit()) {
            "无法保存 WebDAV 配置"
        }
        return text
    }

    override fun logout() {
        check(prefs.edit().clear().commit())
    }

    override fun accessToken(): String {
        val token = cipher.decrypt(requireNotNull(prefs.getString("account", null)) { "请先绑定 WebDAV" }, "webdav")
        // Older bindings get a label during the next sync, without reading credentials on page refresh.
        if (!prefs.contains("label")) prefs.edit().putString("label", maskedAccount(JSONObject(token).optString("username"))).apply()
        return token
    }

    private fun authorization(a: JSONObject): String {
        val credentials = a.getString("username") + ":" + a.getString("password")
        return "Basic " + Base64.encodeToString(credentials.toByteArray(), Base64.NO_WRAP)
    }

    private fun connection(account: JSONObject, url: URL, method: String): HttpsURLConnection {
        return open(url).apply {
            instanceFollowRedirects = false
            connectTimeout = 15000
            readTimeout = 45000
            requestMethod = method
            setRequestProperty("Authorization", authorization(account))
            setRequestProperty("Cache-Control", "no-cache")
        }
    }

    override fun downloadSyncData(token: String, device: String, merged: JSONObject): String? {
        val account = JSONObject(token)
        val file = URL(account.getString("file"))
        val folder = WebDavDirectory.folder(file)
        val base = URL(file, ".")
        val auth = authorization(account)
        val names = listFiles(folder, auth)
        val firstSync = base.path != folder.url.path
        if (names == null) {
            val revision = sharedRevision(account, folder.url, merged)
            if (revision == "*" && firstSync) fetch(account, file, merged, listed = false)
            return revision
        }
        if (names.isEmpty() && firstSync) {
            // Older connections stored their files directly in the supplied folder.
            val legacy = listFiles(WebDavDirectory.Folder(base, createIfMissing = false), auth)
            if (legacy == null) fetch(account, file, merged, listed = false)
            else readFiles(account, base, legacy, merged)
        }
        readFiles(account, folder.url, names, merged)
        return null
    }

    private fun readFiles(account: JSONObject, folder: URL, names: Set<String>, merged: JSONObject) {
        for (name in names) {
            require(name == DAV_SHARED_FILE || snapshot.matches(name)) { "WebDAV 同步文件名无效" }
            fetch(account, URL(folder, name), merged, listed = true)
        }
    }

    // Only servers without listing support need a shared file and conditional PUT.
    private fun sharedRevision(account: JSONObject, folder: URL, merged: JSONObject): String {
        val tag = fetch(account, URL(folder, DAV_SHARED_FILE), merged, listed = false) ?: return "*"
        check(tag.length >= 2 && tag.startsWith('"') && tag.endsWith('"')) {
            "WebDAV 不支持列目录，更新共享文件需要强 ETag"
        }
        return tag
    }

    private fun fetch(account: JSONObject, file: URL, merged: JSONObject, listed: Boolean): String? {
        val conn = connection(account, file, "GET")
        try {
            val code = conn.responseCode
            if (code == 404 && !listed) return null
            check(code == 200) { WebDavDirectory.failure(code, "读取同步文件") }
            val tag = conn.getHeaderField("ETag").orEmpty()
            val bytes = conn.inputStream.use { it.readDavBytes(SyncProtocol.LIMIT) }
            SyncProtocol.merge(merged, JSONObject(bytes.toString(Charsets.UTF_8)))
            return tag
        } finally {
            conn.disconnect()
        }
    }

    private fun put(token: String, device: String, merged: JSONObject, etag: String?): Boolean {
        val data = SyncProtocol.wire(merged).toString().toByteArray()
        require(data.size <= SyncProtocol.LIMIT) { "同步文件过大" }
        val account = JSONObject(token)
        val file = URL(account.getString("file"))
        val folder = WebDavDirectory.folder(file)
        val target = if (etag == null) {
            val name = filename(device)
            require(snapshot.matches(name)) { "同步设备编号无效" }
            URL(folder.url, name)
        } else URL(folder.url, DAV_SHARED_FILE)
        val conn = connection(account, target, "PUT")
        try {
            if (etag != null) {
                conn.setRequestProperty(if (etag == "*") "If-None-Match" else "If-Match", etag)
            }
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(data.size)
            conn.outputStream.use { it.write(data) }
            val code = conn.responseCode
            if (etag == "*" && (code == 404 || code == 409)) {
                createFolder(folder.url, authorization(account))
                return false
            }
            if (code == 412) return false
            check(code == 200 || code == 201 || code == 204) { WebDavDirectory.failure(code, "写入同步文件") }
            return true
        } finally {
            conn.disconnect()
        }
    }

    override fun uploadSyncData(token: String, device: String, merged: JSONObject, own: String?) {
        check(put(token, device, merged, own)) { "远端资料已更新，请重试" }
    }

    override fun deleteDeviceFile(token: String, device: String) {
        val name = deviceFileForDeletion(device)
        val account = JSONObject(token)
        val folder = WebDavDirectory.folder(URL(account.getString("file")))
        // Never create folders, follow a listing href, or delete the shared fallback.
        val names = listFiles(WebDavDirectory.Folder(folder.url, createIfMissing = false), authorization(account))
            ?: throw SharedWebDavFile()
        if (name !in names) return
        val file = URL(folder.url, name)
        // Confirm this is a sync document before issuing DELETE (which can be
        // recursive for WebDAV collections). Pin the revision when possible.
        val tag = fetch(account, file, SyncProtocol.empty(), listed = false) ?: return
        val conn = connection(account, file, "DELETE")
        try {
            if (tag.length >= 2 && tag.startsWith('"') && tag.endsWith('"')) conn.setRequestProperty("If-Match", tag)
            val code = conn.responseCode
            check(code == 200 || code == 204 || code == 404) { WebDavDirectory.failure(code, "删除本机同步文件") }
        } finally {
            conn.disconnect()
        }
    }

    override fun exchangeSyncData(token: String, device: String, merged: JSONObject, prepare: (JSONObject) -> Unit) {
        repeat(3) {
            val rev = downloadSyncData(token, device, merged)
            prepare(merged)
            if (put(token, device, merged, rev)) return
        }
        error("其他设备正在更新 WebDAV 文件，请稍后同步")
    }
}

internal class SharedWebDavFile : IllegalStateException()
