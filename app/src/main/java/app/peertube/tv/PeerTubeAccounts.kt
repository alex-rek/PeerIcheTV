package app.peertube.tv

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import android.util.AtomicFile
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.security.KeyStore

internal class AccountAuthFailure(val reason: String, val status: Int = 0, cause: Throwable? = null) : java.io.IOException(reason, cause)
@androidx.annotation.Keep
internal data class AccountOAuthClient(
    @field:SerializedName(value = "id", alternate = ["a"]) val id: String,
    @field:SerializedName(value = "secret", alternate = ["b"]) val secret: String
) { override fun toString() = "AccountOAuthClient(redacted)" }
internal data class AccountOAuthTokens(val access: String, val refresh: String, val expiresIn: Long) { override fun toString() = "AccountOAuthTokens(redacted)" }
@androidx.annotation.Keep
internal data class AccountProfile(
    @field:SerializedName(value = "userId", alternate = ["a"]) val userId: Long,
    @field:SerializedName(value = "username", alternate = ["b"]) val username: String,
    @field:SerializedName(value = "displayName", alternate = ["c"]) val displayName: String,
    @field:SerializedName(value = "avatar", alternate = ["d"]) val avatar: String?
)
@androidx.annotation.Keep
internal data class AccountSession(
    @field:SerializedName(value = "server", alternate = ["a"]) val server: String,
    @field:SerializedName(value = "client", alternate = ["b"]) val client: AccountOAuthClient,
    @field:SerializedName(value = "access", alternate = ["c"]) val access: String,
    @field:SerializedName(value = "refresh", alternate = ["d"]) val refresh: String,
    @field:SerializedName(value = "expiresAt", alternate = ["e"]) val expiresAt: Long,
    @field:SerializedName(value = "profile", alternate = ["f"]) val profile: AccountProfile,
    @field:SerializedName(value = "needsLogin", alternate = ["g"]) val needsLogin: Boolean = false
) {
    val id get() = "$server|${profile.userId}"
    override fun toString() = "AccountSession(server=$server, credentials=redacted)"
}
@androidx.annotation.Keep
internal data class StoredPeerTubeAccounts(
    @field:SerializedName(value = "sessions", alternate = ["a"]) val sessions: List<AccountSession> = emptyList(),
    @field:SerializedName(value = "activeId", alternate = ["b"]) val activeId: String? = null
)
internal data class PeerTubeAccountSummary(val id: String, val server: String, val username: String, val displayName: String, val avatar: String?, val needsLogin: Boolean)
internal data class PeerTubeAccountsState(val ready: Boolean = false, val accounts: List<PeerTubeAccountSummary> = emptyList(), val activeId: String? = null, val storageError: Boolean = false) {
    val active get() = accounts.firstOrNull { it.id == activeId }
}

internal fun accountServerOrigin(input: String): String {
    val raw = input.trim().let { if (it.contains("://")) it else "https://$it" }
    val uri = runCatching { URI(raw) }.getOrNull() ?: throw AccountAuthFailure("invalid_server")
    if (!uri.scheme.equals("https", true) || uri.host.isNullOrBlank() || uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
        uri.path.orEmpty() !in listOf("", "/") || uri.port !in -1..65535 || uri.port == 0) throw AccountAuthFailure("invalid_server")
    return "https://${uri.host.lowercase(Locale.ROOT)}${if (uri.port > 0 && uri.port != 443) ":${uri.port}" else ""}"
}

internal fun validSubscriptionHandle(value: String): String {
    val name = value.substringBeforeLast('@', "")
    val host = value.substringAfterLast('@', "")
    if (!name.matches(Regex("[A-Za-z0-9_.:-]{1,200}")) || host.isBlank()) throw AccountAuthFailure("invalid_channel")
    val origin = accountServerOrigin("https://$host")
    return "$name@${URI(origin).authority}"
}

private const val WATCH_LATER_PLAYLIST_TYPE = 2
private const val PLAYLIST_PAGE_SIZE = 50
private const val MAX_PLAYLIST_PAGES = 200
private const val REGULAR_PLAYLIST_TYPE = 1
private const val PRIVATE_PLAYLIST_PRIVACY = 3

private class PeerTubeAccountTransport(private val client: () -> OkHttpClient) {
    private val gson = Gson()
    private fun request(server: String, path: String, token: String? = null) = Request.Builder()
        .url(accountServerOrigin(server) + path).header("Accept", "application/json").apply { if (token != null) header("Authorization", "Bearer $token") }
    private suspend fun execute(request: Request, empty: Boolean = false): JsonObject = withContext(Dispatchers.IO) {
        client().newCall(request).execute().use { response ->
            val body = response.body
            if (body.contentLength() > 1_048_576) throw AccountAuthFailure("invalid_response")
            val bytes = java.io.ByteArrayOutputStream()
            body.byteStream().use { input ->
                val buffer = ByteArray(8192)
                while (bytes.size() <= 1_048_576) {
                    val count = input.read(buffer, 0, minOf(buffer.size, 1_048_577 - bytes.size()))
                    if (count < 0) break
                    bytes.write(buffer, 0, count)
                }
            }
            if (bytes.size() > 1_048_576) throw AccountAuthFailure("invalid_response")
            val text = bytes.toString(Charsets.UTF_8.name())
            val json = runCatching { gson.fromJson(text, JsonObject::class.java) }.getOrNull()
            if (!response.isSuccessful) {
                val code = runCatching { json?.get("code")?.asString ?: json?.get("error")?.asString }.getOrNull().orEmpty()
                val reason = when {
                    code.contains("two_factor", true) || code.contains("two-factor", true) || code.contains("otp", true) -> "two_factor"
                    code in setOf("invalid_grant", "invalid_token", "invalid_client") -> "invalid_credentials"
                    response.code == 301 || response.code == 302 || response.code == 303 || response.code == 307 || response.code == 308 -> "redirect"
                    response.code == 401 -> "invalid_credentials"
                    response.code == 403 -> "forbidden"
                    response.code == 404 -> "not_peertube"
                    response.code == 429 -> "rate_limited"
                    response.code >= 500 -> "server_error"
                    else -> "request_failed"
                }
                throw AccountAuthFailure(reason, response.code)
            }
            if (empty) JsonObject() else json ?: throw AccountAuthFailure("invalid_response")
        }
    }
    private fun JsonObject.text(name: String) = runCatching { get(name)?.asString }.getOrNull().orEmpty()
    private fun tokens(json: JsonObject): AccountOAuthTokens {
        val access = json.text("access_token"); val refresh = json.text("refresh_token")
        val expires = runCatching { json.get("expires_in").asLong }.getOrDefault(0)
        if (access.isBlank() || refresh.isBlank() || expires !in 1..31_536_000 || json.text("token_type").lowercase(Locale.ROOT) != "bearer") throw AccountAuthFailure("invalid_response")
        return AccountOAuthTokens(access, refresh, expires)
    }
    suspend fun oauthClient(server: String): AccountOAuthClient {
        val json = execute(request(server, "/api/v1/oauth-clients/local").build())
        return AccountOAuthClient(json.text("client_id"), json.text("client_secret")).also {
            if (it.id.isBlank() || it.secret.isBlank()) throw AccountAuthFailure("not_peertube")
        }
    }
    suspend fun login(server: String, oauth: AccountOAuthClient, username: String, password: String, otp: String): AccountOAuthTokens {
        val body = FormBody.Builder().add("client_id", oauth.id).add("client_secret", oauth.secret).add("grant_type", "password")
            .add("response_type", "code").add("username", username).add("password", password).build()
        return tokens(execute(request(server, "/api/v1/users/token").apply { if (otp.isNotBlank()) header("x-peertube-otp", otp) }.post(body).build()))
    }
    suspend fun refresh(server: String, oauth: AccountOAuthClient, token: String): AccountOAuthTokens {
        val body = FormBody.Builder().add("client_id", oauth.id).add("client_secret", oauth.secret).add("grant_type", "refresh_token").add("refresh_token", token).build()
        return tokens(execute(request(server, "/api/v1/users/token").post(body).build()))
    }
    suspend fun me(server: String, token: String): AccountProfile {
        val json = execute(request(server, "/api/v1/users/me", token).build())
        val id = runCatching { json.get("id").asLong }.getOrDefault(0)
        val username = json.text("username")
        if (id <= 0 || username.isBlank()) throw AccountAuthFailure("invalid_response")
        val account = runCatching { json.getAsJsonObject("account") }.getOrNull()
        val display = account?.text("displayName")?.takeIf(String::isNotBlank) ?: username
        val avatar = runCatching { account?.getAsJsonArray("avatars")?.firstOrNull()?.asJsonObject?.let { it.text("fileUrl").ifBlank { it.text("path") } } }.getOrNull()
        val safeAvatar = avatar?.takeIf(String::isNotBlank)?.let { value -> runCatching {
            URI(accountServerOrigin(server) + "/").resolve(value).takeIf { it.scheme == "https" && it.userInfo == null && it.host != null }?.toString()
        }.getOrNull() }
        return AccountProfile(id, username, display, safeAvatar)
    }
    suspend fun subscriptions(server: String, token: String, start: Int): JsonObject =
        execute(request(server, "/api/v1/users/me/subscriptions?start=${start.coerceAtLeast(0)}&count=100", token).build())
    suspend fun history(server: String, token: String, start: Int): JsonObject =
        execute(request(server, "/api/v1/users/me/history/videos?start=${start.coerceAtLeast(0)}&count=100", token).build())
    suspend fun notifyWatching(server: String, token: String, uuid: String, currentTimeSeconds: Int, sessionId: String) {
        if (!uuid.matches(Regex("[A-Za-z0-9_-]{1,128}"))) throw AccountAuthFailure("invalid_response")
        val body = JsonObject().apply {
            addProperty("currentTime", currentTimeSeconds.coerceAtLeast(0))
            addProperty("sessionId", sessionId)
            addProperty("client", "PeerTubeTV")
            addProperty("device", "smarttv")
            addProperty("operatingSystem", "Android")
        }
        val request = request(server, "/api/v1/videos/${android.net.Uri.encode(uuid)}/views", token)
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        execute(request, empty = true)
    }
    /** The account server's numeric id for a video, or null when it does not know the video. */
    suspend fun videoId(server: String, token: String, uuid: String): Long? {
        if (!uuid.matches(Regex("[A-Za-z0-9_-]{1,128}"))) throw AccountAuthFailure("invalid_response")
        return try {
            runCatching { execute(request(server, "/api/v1/videos/${android.net.Uri.encode(uuid)}", token).build()).get("id").asLong }.getOrElse {
                if (it is AccountAuthFailure) throw it else throw AccountAuthFailure("invalid_response")
            }
        } catch (failure: AccountAuthFailure) { if (failure.status == 404) null else throw failure }
    }
    suspend fun removeHistoryVideo(server: String, token: String, videoId: Long) {
        execute(request(server, "/api/v1/users/me/history/videos/$videoId", token).delete().build(), empty = true)
    }
    /** Removes server history up to [beforeDate] (ISO 8601). */
    suspend fun clearHistory(server: String, token: String, beforeDate: String) {
        val body = JsonObject().apply { addProperty("beforeDate", beforeDate) }
        execute(request(server, "/api/v1/users/me/history/videos/remove", token).header("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build(), empty = true)
    }
    suspend fun historyEnabled(server: String, token: String): Boolean =
        runCatching { execute(request(server, "/api/v1/users/me", token).build()).get("videosHistoryEnabled")?.takeUnless { it.isJsonNull }?.asBoolean }.getOrNull() ?: true
    suspend fun deleteHistory(server: String, token: String, uuid: String) {
        if (!uuid.matches(Regex("[A-Za-z0-9_-]{1,128}"))) throw AccountAuthFailure("invalid_response")
        execute(request(server, "/api/v1/users/me/history/videos/${android.net.Uri.encode(uuid)}", token).delete().build(), empty = true)
    }
    suspend fun hasSubscription(server: String, token: String, handle: String): Boolean {
        val validHandle = validSubscriptionHandle(handle)
        return try {
            execute(request(server, "/api/v1/users/me/subscriptions/${android.net.Uri.encode(validHandle)}", token).build())
            true
        } catch (failure: AccountAuthFailure) {
            if (failure.status == 404) false else throw failure
        }
    }
    suspend fun subscriptionVideos(server: String, token: String, start: Int): JsonObject =
        execute(request(server, "/api/v1/users/me/subscriptions/videos?start=${start.coerceAtLeast(0)}&count=30&sort=-publishedAt", token).build())
    suspend fun setSubscription(server: String, token: String, handle: String, subscribed: Boolean) {
        val validHandle = validSubscriptionHandle(handle)
        val request = if (subscribed) {
            val body = com.google.gson.JsonObject().apply { addProperty("uri", validHandle) }
            Request.Builder().url(accountServerOrigin(server) + "/api/v1/users/me/subscriptions")
                .header("Accept", "application/json").header("Content-Type", "application/json")
                .header("Authorization", "Bearer $token")
                .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        } else {
            Request.Builder().url(accountServerOrigin(server) + "/api/v1/users/me/subscriptions/${android.net.Uri.encode(validHandle)}")
                .header("Accept", "application/json").header("Authorization", "Bearer $token").delete().build()
        }
        execute(request, empty = true)
    }
    suspend fun watchLaterPlaylistId(server: String, token: String, username: String): Long {
        val me = execute(request(server, "/api/v1/users/me", token).build())
        val special = runCatching {
            me.getAsJsonArray("specialPlaylists")?.map { it.asJsonObject }?.firstOrNull { it.get("type").asInt == WATCH_LATER_PLAYLIST_TYPE }?.get("id")?.asLong
        }.getOrNull()
        if (special != null && special > 0) return special
        val owned = execute(request(server, "/api/v1/accounts/${android.net.Uri.encode(username)}/video-playlists?playlistType=$WATCH_LATER_PLAYLIST_TYPE&start=0&count=5", token).build())
        return runCatching {
            owned.getAsJsonArray("data").map { it.asJsonObject }.first { it.getAsJsonObject("type").get("id").asInt == WATCH_LATER_PLAYLIST_TYPE }.get("id").asLong
        }.getOrNull()?.takeIf { it > 0 }
            ?: throw AccountAuthFailure("invalid_response")
    }
    suspend fun playlistElements(server: String, token: String, playlistId: Long, start: Int): JsonObject =
        execute(request(server, "/api/v1/video-playlists/$playlistId/videos?start=${start.coerceAtLeast(0)}&count=$PLAYLIST_PAGE_SIZE", token).build())
    suspend fun addPlaylistVideo(server: String, token: String, playlistId: Long, uuid: String): Long {
        if (!uuid.matches(Regex("[A-Za-z0-9_-]{1,128}"))) throw AccountAuthFailure("invalid_response")
        val body = JsonObject().apply { addProperty("videoId", uuid) }
        val json = execute(request(server, "/api/v1/video-playlists/$playlistId/videos", token)
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build())
        return runCatching { json.getAsJsonObject("videoPlaylistElement").get("id").asLong }.getOrNull()?.takeIf { it > 0 }
            ?: throw AccountAuthFailure("invalid_response")
    }
    suspend fun removePlaylistElement(server: String, token: String, playlistId: Long, elementId: Long) {
        execute(request(server, "/api/v1/video-playlists/$playlistId/videos/$elementId", token).delete().build(), empty = true)
    }
    /** One page of the account's regular playlists (private ones included for the owner). */
    suspend fun regularPlaylists(server: String, token: String, username: String, start: Int): JsonObject =
        execute(request(server, "/api/v1/accounts/${android.net.Uri.encode(username)}/video-playlists?playlistType=$REGULAR_PLAYLIST_TYPE&start=${start.coerceAtLeast(0)}&count=100", token).build())
    /** Private playlists need no channel and are never shown to anyone else. */
    suspend fun createPrivatePlaylist(server: String, token: String, name: String): Long {
        val title = name.trim()
        if (title.length !in 1..120) throw AccountAuthFailure("invalid_playlist")
        val body = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart("displayName", title).addFormDataPart("privacy", PRIVATE_PLAYLIST_PRIVACY.toString()).build()
        val json = execute(request(server, "/api/v1/video-playlists", token).post(body).build())
        return runCatching { json.getAsJsonObject("videoPlaylist").get("id").asLong }.getOrNull()?.takeIf { it > 0 }
            ?: throw AccountAuthFailure("invalid_response")
    }
    suspend fun deletePlaylist(server: String, token: String, playlistId: Long) {
        execute(request(server, "/api/v1/video-playlists/$playlistId", token).delete().build(), empty = true)
    }
    /** Makes a video from another instance known to the account's server by searching for its URL. */
    suspend fun importRemoteVideo(server: String, token: String, videoUrl: String) {
        execute(request(server, "/api/v1/search/videos?search=${android.net.Uri.encode(videoUrl)}&count=1", token).build())
    }
    suspend fun revoke(server: String, token: String) { execute(request(server, "/api/v1/users/revoke-token", token).post(FormBody.Builder().build()).build(), true) }
}

private class EncryptedPeerTubeAccountStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "peertube-account-sessions.bin"))
    private val gson = Gson()
    private fun hasStoreFile() = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists() || File(file.baseFile.path + ".new").exists()
    private fun key(createIfMissing: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("peertubetv.account.v1", null) as? SecretKey)?.let { return it }
        if (!createIfMissing) throw AccountAuthFailure("storage_key_missing")
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("peertubetv.account.v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }
    suspend fun load(): StoredPeerTubeAccounts = withContext(Dispatchers.IO) {
        if (!hasStoreFile()) return@withContext StoredPeerTubeAccounts()
        val secret = key(createIfMissing = false)
        val input = try { file.openRead() } catch (error: java.io.FileNotFoundException) {
            if (hasStoreFile()) throw error
            return@withContext StoredPeerTubeAccounts()
        }
        val bytes = input.use { it.readBytes().also { require(it.size in 29..1_048_576) } }
        require(bytes[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        val plain = try { cipher.doFinal(bytes, 13, bytes.size - 13) } catch (error: javax.crypto.AEADBadTagException) {
            throw AccountAuthFailure("storage_key_mismatch", cause = error)
        }
        try { gson.fromJson(plain.toString(Charsets.UTF_8), StoredPeerTubeAccounts::class.java) ?: throw AccountAuthFailure("storage_error") }
        finally { plain.fill(0) }
    }
    suspend fun save(data: StoredPeerTubeAccounts) = withContext(Dispatchers.IO) {
        val plain = gson.toJson(data).toByteArray(Charsets.UTF_8)
        val encrypted = try { val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key(createIfMissing = true)); byteArrayOf(1) + cipher.iv + cipher.doFinal(plain) } finally { plain.fill(0) }
        val stream = file.startWrite()
        try { stream.write(encrypted); file.finishWrite(stream) } catch (error: Exception) { file.failWrite(stream); throw error }
    }
    suspend fun clear() = withContext(Dispatchers.IO) {
        file.delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("peertubetv.account.v1") }
    }
}

internal class PeerTubeAccountManager(context: Context) {
    private val store = EncryptedPeerTubeAccountStore(context.applicationContext)
    @Volatile private var api = PeerTubeAccountTransport { ApiFactory.authHttpClient() }
    private val mutex = Mutex()
    private var saved = StoredPeerTubeAccounts()
    private var loaded = false
    private val mutable = MutableStateFlow(PeerTubeAccountsState())
    val state = mutable.asStateFlow()
    private fun publish(error: Boolean = false) { mutable.value = PeerTubeAccountsState(true, saved.sessions.map { PeerTubeAccountSummary(it.id, it.server, it.profile.username, it.profile.displayName, it.profile.avatar, it.needsLogin) }, saved.activeId, error) }
    private suspend fun initializeLocked() {
        if (loaded) return
        try {
            val data = store.load()
            require(data.sessions.size <= 20 && data.sessions.map { it.id }.distinct().size == data.sessions.size)
            data.sessions.forEach { require(accountServerOrigin(it.server) == it.server && it.profile.userId > 0 && it.profile.username.isNotBlank()) }
            saved = data.copy(activeId = data.activeId?.takeIf { id -> data.sessions.any { it.id == id } } ?: data.sessions.firstOrNull()?.id)
            loaded = true; publish()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            Log.e("PeerTubeAccountStore", "Encrypted account store read failed (${error.javaClass.name})", error)
            publish(true)
            throw if (error is AccountAuthFailure) error else AccountAuthFailure("storage_read_error", cause = error)
        }
    }
    suspend fun initialize() = mutex.withLock { initializeLocked() }
    private suspend fun commit(next: StoredPeerTubeAccounts) {
        withContext(NonCancellable) { try { store.save(next) } catch (error: Exception) {
            Log.e("PeerTubeAccountStore", "Encrypted account store write failed (${error.javaClass.name})", error)
            throw AccountAuthFailure("storage_write_error", cause = error)
        }; saved = next; publish() }
    }
    private fun expiry(tokens: AccountOAuthTokens): Long {
        if (tokens.access.isBlank() || tokens.refresh.isBlank() || tokens.expiresIn !in 1..31_536_000) throw AccountAuthFailure("invalid_response")
        return System.currentTimeMillis() + tokens.expiresIn * 1000
    }
    suspend fun login(serverInput: String, usernameInput: String, password: String, otp: String): PeerTubeAccountSummary = mutex.withLock {
        initializeLocked()
        val server = accountServerOrigin(serverInput); val username = usernameInput.trim()
        if (username.isBlank() || password.isEmpty()) throw AccountAuthFailure("missing_credentials")
        val oauth = api.oauthClient(server)
        val tokens = api.login(server, oauth, username, password, otp.trim())
        try {
            val profile = api.me(server, tokens.access)
            val session = AccountSession(server, oauth, tokens.access, tokens.refresh, expiry(tokens), profile)
            if (saved.sessions.size >= 20 && saved.sessions.none { it.id == session.id }) throw AccountAuthFailure("account_limit")
            commit(StoredPeerTubeAccounts(saved.sessions.filterNot { it.id == session.id } + session, session.id))
            state.value.active!!
        } catch (error: Exception) {
            if (saved.sessions.none { it.server == server && it.access == tokens.access }) withContext(NonCancellable) { withTimeoutOrNull(3000) { runCatching { api.revoke(server, tokens.access) } } }
            throw error
        }
    }
    suspend fun activate(id: String) = mutex.withLock { initialize(); if (saved.sessions.none { it.id == id }) throw AccountAuthFailure("session_expired"); commit(saved.copy(activeId = id)) }
    suspend fun refreshProfile(id: String): PeerTubeAccountSummary = mutex.withLock {
        initializeLocked()
        val old = saved.sessions.firstOrNull { it.id == id } ?: throw AccountAuthFailure("session_expired")
        if (old.needsLogin) throw AccountAuthFailure("session_expired")
        var session = old
        if (session.expiresAt <= System.currentTimeMillis() + 60_000) session = refresh(session)
        val profile = try { api.me(session.server, session.access) } catch (error: AccountAuthFailure) {
            if (error.status != 401) throw error
            session = refresh(session); api.me(session.server, session.access)
        }
        if (profile.userId != session.profile.userId) throw AccountAuthFailure("invalid_response")
        commit(saved.copy(sessions = saved.sessions.map { if (it.id == id) session.copy(profile = profile) else it }))
        state.value.accounts.first { it.id == id }
    }
    private suspend fun <T> withAccountToken(id: String, action: suspend (AccountSession) -> T): T = mutex.withLock {
        initializeLocked()
        var session = saved.sessions.firstOrNull { it.id == id && !it.needsLogin } ?: throw AccountAuthFailure("session_expired")
        if (session.expiresAt <= System.currentTimeMillis() + 60_000) session = refresh(session)
        try { action(session) } catch (failure: AccountAuthFailure) {
            if (failure.status != 401) throw failure
            session = refresh(session)
            action(session)
        }
    }
    suspend fun subscriptions(id: String, start: Int): JsonObject = withAccountToken(id) { api.subscriptions(it.server, it.access, start) }
    suspend fun history(id: String, start: Int): JsonObject = withAccountToken(id) { api.history(it.server, it.access, start) }
    suspend fun notifyWatching(id: String, videoServer: String, uuid: String, currentTimeSeconds: Int, sessionId: String) = withAccountToken(id) { session ->
        if (runCatching { accountServerOrigin(videoServer) }.getOrNull() == session.server) {
            api.notifyWatching(session.server, session.access, uuid, currentTimeSeconds, sessionId)
        }
    }
    suspend fun deleteHistory(id: String, uuid: String) = withAccountToken(id) { api.deleteHistory(it.server, it.access, uuid) }
    /** Removes one video from server history; a video the server no longer knows counts as removed. */
    suspend fun removeHistoryVideo(id: String, uuid: String) = withAccountToken(id) { session ->
        val videoId = api.videoId(session.server, session.access, uuid) ?: return@withAccountToken
        try { api.removeHistoryVideo(session.server, session.access, videoId) }
        catch (failure: AccountAuthFailure) { if (failure.status != 404) throw failure }
    }
    suspend fun clearHistory(id: String, beforeDate: String) = withAccountToken(id) { api.clearHistory(it.server, it.access, beforeDate) }
    suspend fun historyEnabled(id: String): Boolean = withAccountToken(id) { api.historyEnabled(it.server, it.access) }
    suspend fun hasSubscription(id: String, handle: String): Boolean = withAccountToken(id) { api.hasSubscription(it.server, it.access, handle) }
    suspend fun subscriptionVideos(id: String, start: Int): JsonObject = withAccountToken(id) { api.subscriptionVideos(it.server, it.access, start) }
    suspend fun setSubscription(id: String, handle: String, subscribed: Boolean) = withAccountToken(id) {
        api.setSubscription(it.server, it.access, handle, subscribed); Unit
    }
    suspend fun watchLaterPlaylistId(id: String): Long = withAccountToken(id) { api.watchLaterPlaylistId(it.server, it.access, it.profile.username) }
    /** The whole list, or a failure: a partial list would look like videos removed on the server. */
    suspend fun watchLaterItems(id: String, playlistId: Long): List<RemoteWatchLaterItem> {
        val items = ArrayList<RemoteWatchLaterItem>()
        var start = 0
        repeat(MAX_PLAYLIST_PAGES) {
            val (server, page) = withAccountToken(id) { it.server to api.playlistElements(it.server, it.access, playlistId, start) }
            val elements = page.getAsJsonArray("data") ?: throw AccountAuthFailure("invalid_response")
            elements.forEach { element -> parseWatchLaterElement(element.asJsonObject, server)?.let(items::add) }
            start += elements.size()
            val total = runCatching { page.get("total").asInt }.getOrDefault(start)
            if (elements.size() == 0 || start >= total) return items
        }
        throw AccountAuthFailure("invalid_response")
    }
    private fun parseWatchLaterElement(element: JsonObject, server: String): RemoteWatchLaterItem? {
        val elementId = runCatching { element.get("id").asLong }.getOrNull()?.takeIf { it > 0 } ?: throw AccountAuthFailure("invalid_response")
        // Deleted or private videos come back without a video object; they stay on the server untouched.
        val json = element.get("video")?.takeIf { it.isJsonObject } ?: return null
        val video = runCatching { PeerTubeGson.instance.fromJson(json, Video::class.java) }.getOrNull()?.takeIf { !it.uuid.isNullOrBlank() } ?: return null
        val host = video.host?.takeIf(String::isNotBlank) ?: video.channel?.host ?: video.account?.host ?: URI(server).authority
        return RemoteWatchLaterItem(video.copy(host = host), elementId)
    }
    /** Every regular playlist of the account, or a failure: a partial list would look like playlists deleted on the server. */
    suspend fun regularPlaylists(id: String): List<RemotePlaylist> {
        val result = ArrayList<RemotePlaylist>()
        var start = 0
        repeat(MAX_PLAYLIST_PAGES) {
            val page = withAccountToken(id) { api.regularPlaylists(it.server, it.access, it.profile.username, start) }
            val rows = page.getAsJsonArray("data") ?: throw AccountAuthFailure("invalid_response")
            rows.forEach { element ->
                val json = element.asJsonObject
                val playlistId = runCatching { json.get("id").asLong }.getOrNull()?.takeIf { it > 0 } ?: throw AccountAuthFailure("invalid_response")
                val type = runCatching { json.getAsJsonObject("type").get("id").asInt }.getOrDefault(REGULAR_PLAYLIST_TYPE)
                val name = runCatching { json.get("displayName").asString }.getOrNull().orEmpty().trim()
                if (type == REGULAR_PLAYLIST_TYPE && name.isNotEmpty()) result += RemotePlaylist(playlistId, name)
            }
            start += rows.size()
            val total = runCatching { page.get("total").asInt }.getOrNull() ?: throw AccountAuthFailure("invalid_response")
            if (start >= total) return result
            if (rows.size() == 0) throw AccountAuthFailure("invalid_response")
        }
        throw AccountAuthFailure("invalid_response")
    }
    suspend fun createPlaylist(id: String, name: String): Long = withAccountToken(id) { api.createPrivatePlaylist(it.server, it.access, name) }
    /** A 404 means the playlist is already gone, which is what was asked for. */
    suspend fun deletePlaylist(id: String, playlistId: Long) = withAccountToken(id) { session ->
        try { api.deletePlaylist(session.server, session.access, playlistId) }
        catch (failure: AccountAuthFailure) { if (failure.status != 404) throw failure }
    }
    /** Returns null when the server cannot take this video, so it is kept on this device only. */
    suspend fun addToPlaylist(id: String, playlistId: Long, video: Video): Long? = withAccountToken(id) { session ->
        fun refused(failure: AccountAuthFailure) = failure.status == 400 || failure.status == 403 || failure.status == 404 || failure.status == 409
        try {
            api.addPlaylistVideo(session.server, session.access, playlistId, video.uuid)
        } catch (failure: AccountAuthFailure) {
            if (!refused(failure)) throw failure
            val origin = video.sourceServer(session.server).trimEnd('/')
            if (failure.status != 404 || origin == session.server) return@withAccountToken null
            try {
                api.importRemoteVideo(session.server, session.access, "$origin/videos/watch/${video.uuid}")
                api.addPlaylistVideo(session.server, session.access, playlistId, video.uuid)
            } catch (retry: AccountAuthFailure) {
                if (refused(retry)) null else throw retry
            }
        }
    }
    /** A 404 means the entry is already gone, which is what was asked for. */
    suspend fun removeFromPlaylist(id: String, playlistId: Long, elementId: Long) = withAccountToken(id) { session ->
        try { api.removePlaylistElement(session.server, session.access, playlistId, elementId) }
        catch (failure: AccountAuthFailure) { if (failure.status != 404) throw failure }
    }
    private suspend fun refresh(session: AccountSession): AccountSession {
        val tokens = try { api.refresh(session.server, session.client, session.refresh) } catch (error: AccountAuthFailure) {
            if (error.status == 401 || error.reason == "invalid_credentials") {
                val expired = session.copy(access = "", refresh = "", needsLogin = true)
                commit(saved.copy(sessions = saved.sessions.map { if (it.id == session.id) expired else it }))
                throw AccountAuthFailure("session_expired")
            }; throw error
        }
        val next = session.copy(access = tokens.access, refresh = tokens.refresh, expiresAt = expiry(tokens))
        commit(saved.copy(sessions = saved.sessions.map { if (it.id == session.id) next else it }))
        return next
    }
    suspend fun logout(id: String) {
        val session = mutex.withLock {
            initializeLocked(); val found = saved.sessions.firstOrNull { it.id == id } ?: return
            val remaining = saved.sessions.filterNot { it.id == id }
            commit(StoredPeerTubeAccounts(remaining, if (saved.activeId == id) remaining.firstOrNull()?.id else saved.activeId)); found
        }
        if (!session.needsLogin && session.access.isNotBlank()) withContext(NonCancellable) { withTimeoutOrNull(4000) { runCatching { api.revoke(session.server, session.access) } } }
    }
    suspend fun reset() = mutex.withLock { store.clear(); saved = StoredPeerTubeAccounts(); loaded = true; publish() }
}

internal object PeerTubeAccounts {
    @Volatile private var instance: PeerTubeAccountManager? = null
    fun get(context: Context) = instance ?: synchronized(this) { instance ?: PeerTubeAccountManager(context).also { instance = it } }
}
