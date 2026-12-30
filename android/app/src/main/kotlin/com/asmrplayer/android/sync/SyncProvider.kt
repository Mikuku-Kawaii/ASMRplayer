package com.asmrplayer.android.sync

import android.content.Context
import com.asmrplayer.android.security.TokenCipher
import java.io.ByteArrayOutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import org.json.JSONArray
import org.json.JSONObject

enum class Storage(val title: String) {
    GITHUB("GitHub Gist"),
    ONEDRIVE("OneDrive"),
    WEBDAV("WebDAV"),
    SUPABASE("Supabase"),
}

internal data class BindingStatus(val configured: Boolean, val connected: Boolean, val label: String? = null)

// Only expose an already-masked identifier to the settings UI.
internal fun maskedAccount(name: String): String? {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return null
    val domain = trimmed.substringAfterLast('@', "").takeIf {
        it.contains('.') && it.all { c -> c.isLetterOrDigit() || c in ".-" }
    }
    return trimmed.take(1) + "•••" + (domain?.let { "@$it" } ?: "")
}

internal sealed interface LoginInput {
    data class Email(val email:String,val password:String,val signup:Boolean=false):LoginInput
    data class WebDav(val url:String,val username:String,val password:String):LoginInput
    data class Browser(val response: AuthorizationResponse) : LoginInput

    data class GitHubGrant(val encoded:String):LoginInput
    data class Token(val token: String) : LoginInput
}

internal interface SyncProvider {
    fun login(input: LoginInput): String

    fun logout()

    fun getStatus(): BindingStatus

    fun accessToken(): String

    fun exchangeSyncData(token:String, device:String, merged:JSONObject, prepare: (JSONObject) -> Unit = {}) {
        val own=downloadSyncData(token,device,merged)
        prepare(merged)
        uploadSyncData(token,device,merged,own)
    }
    fun authorizationRequest(): AuthorizationRequest? = null

    fun downloadSyncData(token: String, device: String, merged: JSONObject): String?

    fun uploadSyncData(token: String, device: String, merged: JSONObject, own: String?)

    // Remove only this installation's own copy. Never edit a peer's history.
    fun deleteDeviceFile(token: String, device: String)
}

internal abstract class OAuthSyncProvider(context: Context, private val profile: OAuthProfile) :
    SyncProvider {
    private val auth = StorageOAuth(context, profile = profile)

    override fun getStatus() = BindingStatus(profile.client.isNotEmpty(), auth.connected())

    override fun authorizationRequest() = auth.request()

    override fun login(input: LoginInput) = auth.exchange((input as LoginInput.Browser).response)

    override fun logout() = auth.clear()

    override fun accessToken() = auth.refresh()
}

private const val GISTS = "https://api.github.com/gists"
private const val GRAPH = "https://graph.microsoft.com/v1.0/me/drive/special/approot"
private const val DESCRIPTION = "ASMR Player sync v1"

internal fun filename(device: String) = "asmr-sync-v1-$device.json"

internal fun deviceFileForDeletion(device: String): String =
    filename(device).also { require(snapshot.matches(it)) { "无效的本机设备 ID" } }

internal val snapshot =
    Regex(
        "asmr-sync-v1-[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\.json"
    )

internal interface StorageTransport {
    fun request(
        url: String,
        token: String? = null,
        method: String = "GET",
        body: String? = null,
        limit: Int = SyncProtocol.LIMIT * 2,
    ): String
}

internal object StorageHttp : StorageTransport {
    override fun request(
        url: String,
        token: String?,
        method: String,
        body: String?,
        limit: Int,
    ): String {
        val address = URL(url)
        require(address.protocol == "https" && address.userInfo == null)
        val conn = address.openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 45_000
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", "ASMR-Player-Sync")
            if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                val bytes = body.toByteArray()
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val status = conn.responseCode
            check(if (method == "DELETE") status == 204 else status in 200..299) { "同步存储返回 HTTP $status" }
            if (status == 204) return ""
            val output = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    require(output.size() + n <= limit) { "同步响应超过大小上限" }
                    output.write(buf, 0, n)
                }
            }
            return output.toString("UTF-8")
        } finally {
            conn.disconnect()
        }
    }
}

private fun payload(doc: JSONObject): String =
    SyncProtocol.wire(doc).toString().also { require(it.toByteArray().size <= SyncProtocol.LIMIT) { "同步资料超过大小上限" } }

internal class GitHubGistProvider(
    context: Context,
    private val http: StorageTransport = StorageHttp,
) : SyncProvider {
    private val prefs = context.getSharedPreferences("github-gist-account", Context.MODE_PRIVATE)
    private val cipher = TokenCipher("asmr-github-gist-token-v1")

    override fun getStatus() = BindingStatus(true, prefs.contains("token"))

    override fun login(input: LoginInput): String {
        if(input is LoginInput.GitHubGrant){
            save(input.encoded)
            return GitHubAuthorization.access(input.encoded,::save)
        }
        val t = (input as LoginInput.Token).token.trim()
        require(t.isNotEmpty()) { "请输入具有 Gist 读写权限的 GitHub 令牌" }
        http.request("https://api.github.com/user", t)
        save(t)
        return t
    }
    private fun save(t:String){
        check(prefs.edit().putString("token", cipher.encrypt(t, GISTS)).commit()) {
            "无法保存 GitHub 凭据"
        }
    }

    override fun logout() {
        check(prefs.edit().clear().commit())
    }

    override fun accessToken() =
        GitHubAuthorization.access(cipher.decrypt(requireNotNull(prefs.getString("token", null)) { "请先绑定 GitHub" }, GISTS), ::save)

    private fun forEachSyncGist(token: String, visit: (String, JSONObject) -> Unit) {
        var page = 1
        do {
            val items = JSONArray(http.request("$GISTS?per_page=100&page=$page", token))
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                if (item.getBoolean("public") || item.optString("description") != DESCRIPTION)
                    continue
                val id = item.getString("id")
                require(id.matches(Regex("[0-9a-fA-F]+")))
                val detail = JSONObject(http.request("$GISTS/$id", token))
                if (detail.getBoolean("public") || detail.optString("description") != DESCRIPTION)
                    continue
                visit(id, detail)
            }
            page++
        } while (items.length() == 100)
    }

    override fun deleteDeviceFile(token: String, device: String) {
        val name = deviceFileForDeletion(device)
        // Finish paging before removing any Gists to avoid skipping entries.
        val matches = mutableMapOf<String, Boolean>()
        forEachSyncGist(token) { id, detail ->
            val files = detail.getJSONObject("files")
            if (files.has(name)) {
                check(!detail.optBoolean("truncated"))
                matches[id] = files.length() == 1
            }
        }
        for ((id, soleFile) in matches) {
            if (soleFile) http.request("$GISTS/$id", token, "DELETE")
            else {
                val change = JSONObject().put("files", JSONObject().put(name, JSONObject.NULL))
                http.request("$GISTS/$id", token, "PATCH", change.toString())
            }
        }
    }

    override fun downloadSyncData(token: String, device: String, merged: JSONObject): String? {
        var own: String? = null
        forEachSyncGist(token) { id, detail ->
            val files = detail.getJSONObject("files")
            for (name in files.keys()) {
                if (!snapshot.matches(name)) continue
                val file = files.getJSONObject(name)
                val content =
                    if (file.optBoolean("truncated")) {
                        val raw = URL(file.getString("raw_url"))
                        require(raw.host == "gist.githubusercontent.com" && raw.port == -1)
                        http.request(raw.toString(), limit = SyncProtocol.LIMIT)
                    } else file.getString("content")
                require(content.toByteArray().size <= SyncProtocol.LIMIT)
                SyncProtocol.merge(merged, JSONObject(content))
                if (name == filename(device)) own = id
            }
        }
        return own
    }

    override fun uploadSyncData(token: String, device: String, merged: JSONObject, own: String?) {
        val content = payload(merged)
        require(content.toByteArray().size <= 10_000_000) { "快照超过 Gist API 可下载的 10 MB，请改用其他存储" }
        val data =
            JSONObject()
                .put(
                    "files",
                    JSONObject().put(filename(device), JSONObject().put("content", content)),
                )
        if (own == null)
            http.request(
                GISTS,
                token,
                "POST",
                data.put("public", false).put("description", DESCRIPTION).toString(),
            )
        else http.request("$GISTS/$own", token, "PATCH", data.toString())
    }
}

internal class OneDriveProvider(
    context: Context,
    private val http: StorageTransport = StorageHttp,
) : OAuthSyncProvider(context, StorageOAuth.oneDrive) {
    private fun forEachSyncFile(token: String, visit: (JSONObject) -> Unit) {
        http.request(GRAPH, token)
        var page: String? = "$GRAPH/children"
        while (page != null) {
            val url = URL(page)
            require(url.host == "graph.microsoft.com" && url.port == -1)
            val data = JSONObject(http.request(page, token))
            val files = data.getJSONArray("value")
            for (i in 0 until files.length()) {
                val file = files.getJSONObject(i)
                if (snapshot.matches(file.getString("name")) && file.has("file")) visit(file)
            }
            page = data.optString("@odata.nextLink").takeIf { it.isNotEmpty() }
        }
    }

    override fun deleteDeviceFile(token: String, device: String) {
        val name = deviceFileForDeletion(device)
        var itemId: String? = null
        forEachSyncFile(token) { file ->
            if (file.getString("name") == name) {
                check(!file.has("folder") && !file.has("remoteItem") && itemId == null)
                itemId = file.getString("id").also { require(it.matches(Regex("[a-zA-Z0-9!_-]+"))) }
            }
        }
        itemId?.let { http.request("https://graph.microsoft.com/v1.0/me/drive/items/$it", token, "DELETE") }
    }

    override fun downloadSyncData(token: String, device: String, merged: JSONObject): String? {
        forEachSyncFile(token) { file ->
            val raw = http.request(file.getString("@microsoft.graph.downloadUrl"), limit = SyncProtocol.LIMIT)
            SyncProtocol.merge(merged, JSONObject(raw))
        }
        return null
    }

    override fun uploadSyncData(token: String, device: String, merged: JSONObject, own: String?) {
        http.request("$GRAPH:/${filename(device)}:/content", token, "PUT", payload(merged))
    }
}
