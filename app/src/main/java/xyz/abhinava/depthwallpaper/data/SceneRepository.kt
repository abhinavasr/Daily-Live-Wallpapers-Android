package xyz.abhinava.depthwallpaper.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import xyz.abhinava.depthwallpaper.BuildConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class SceneRepository(private val context: Context) {
    private val prefs = context.getSharedPreferences("depth_scene_cache", Context.MODE_PRIVATE)

    fun loadBundledSample(): DepthScene {
        val json = context.assets.open("wallpapers/sample/scene.json")
            .bufferedReader()
            .use { it.readText() }
        return DepthScene.fromJson(json)
    }

    fun loadCachedOrBundled(): DepthScene {
        val activeId = prefs.getString(KEY_ACTIVE_SCENE_ID, null)
        if (!activeId.isNullOrBlank()) {
            loadStoredScene(activeId)?.let { return it }
        }

        // Backwards compatibility for users who installed the earlier build where the download
        // cache doubled as the active wallpaper cache.
        val cached = prefs.getString(KEY_SCENE_JSON, null)
        if (!cached.isNullOrBlank()) runCatching { return DepthScene.fromJson(cached) }
        return loadBundledSample()
    }

    fun loadSceneForWallpaper(isPreview: Boolean): DepthScene {
        if (isPreview) {
            val pendingId = prefs.getString(KEY_PENDING_SCENE_ID, null)
            if (!pendingId.isNullOrBlank()) {
                loadStoredScene(pendingId)?.let { return it }
            }
        } else {
            val pendingId = prefs.getString(KEY_PENDING_SCENE_ID, null)
            if (!pendingId.isNullOrBlank()) {
                loadStoredScene(pendingId)?.let { scene ->
                    markSceneActive(scene)
                    clearPendingScene()
                    return scene
                }
            }
        }
        return loadCachedOrBundled()
    }

    fun cachedAssetFile(scene: DepthScene, asset: String): File {
        return File(File(context.filesDir, "wallpapers/${scene.id}/assets"), asset.substringAfterLast('/'))
    }

    fun fetchAndCacheToday(): DepthScene {
        val endpoint = "${BuildConfig.API_BASE_URL.trimEnd('/')}/wallpapers/today"
        return fetchAndCacheScene(endpoint)
    }

    fun fetchAndCacheScene(
        sceneUrlOrPath: String,
        onProgress: ((completed: Int, total: Int) -> Unit)? = null
    ): DepthScene {
        val endpoint = absoluteUrl(sceneUrlOrPath)
        val json = httpGetText(endpoint)
        val scene = DepthScene.fromJson(json)
        val downloadableLayers = (scene.layers + scene.animatedLayers).filter { layer ->
            val asset = layer.asset
            !asset.startsWith("generated://") && !asset.startsWith("res://")
        }
        val total = downloadableLayers.size
        onProgress?.invoke(0, total)

        val assetDir = File(context.filesDir, "wallpapers/${scene.id}/assets")
        assetDir.mkdirs()
        var completed = 0
        var firstFailure: Throwable? = null

        for (layer in downloadableLayers) {
            val asset = layer.asset
            val file = cachedAssetFile(scene, asset)
            val assetUrl = resolveAssetUrl(endpoint, asset)
            val result = runCatching {
                if (!file.exists() || file.length() <= 0L) {
                    httpDownload(assetUrl, file)
                }
            }
            if (result.isFailure && firstFailure == null) firstFailure = result.exceptionOrNull()
            completed += 1
            onProgress?.invoke(completed, total)
        }

        // Do not cache a scene whose media failed to download; otherwise the wallpaper can look
        // broken while the UI claims success. Keep the previously cached/bundled wallpaper intact.
        firstFailure?.let { throw IllegalStateException("Could not download wallpaper assets. Check your connection and try again.", it) }

        storeSceneJson(scene, json)
        pruneCachedPacks(scene.id)
        return scene
    }

    /**
     * Each downloaded pack is roughly 15-20 MB of layer PNGs and nothing ever deleted them, so a
     * browsing user's app storage grew without bound. Keeps the most recently downloaded packs plus
     * whatever is currently applied or pending.
     */
    private fun pruneCachedPacks(keepId: String) {
        val root = File(context.filesDir, "wallpapers")
        val dirs = root.listFiles()?.filter { it.isDirectory }.orEmpty()
        if (dirs.size <= MAX_CACHED_PACKS) return
        val protectedIds = setOfNotNull(
            keepId,
            prefs.getString(KEY_ACTIVE_SCENE_ID, null),
            prefs.getString(KEY_PENDING_SCENE_ID, null)
        )
        dirs.filter { it.name !in protectedIds }
            .sortedByDescending { it.lastModified() }
            .drop((MAX_CACHED_PACKS - protectedIds.size).coerceAtLeast(1))
            .forEach { runCatching { it.deleteRecursively() } }
    }

    fun markScenePending(scene: DepthScene) {
        prefs.edit()
            .putString(KEY_PENDING_SCENE_ID, scene.id)
            .putString(KEY_PENDING_SCENE_TITLE, scene.title)
            .putLong(KEY_PENDING_AT, System.currentTimeMillis())
            .apply()
    }

    private fun markSceneActive(scene: DepthScene) {
        val json = sceneJsonFile(scene.id).takeIf { it.exists() }?.readText()
        prefs.edit()
            .putString(KEY_ACTIVE_SCENE_ID, scene.id)
            .putString(KEY_SCENE_ID, scene.id)
            .putString(KEY_SCENE_TITLE, scene.title)
            .apply {
                if (!json.isNullOrBlank()) putString(KEY_SCENE_JSON, json)
            }
            .putLong(KEY_FETCHED_AT, System.currentTimeMillis())
            .apply()
    }

    private fun clearPendingScene() {
        prefs.edit()
            .remove(KEY_PENDING_SCENE_ID)
            .remove(KEY_PENDING_SCENE_TITLE)
            .remove(KEY_PENDING_AT)
            .apply()
    }

    private fun loadStoredScene(sceneId: String): DepthScene? {
        val file = sceneJsonFile(sceneId)
        if (!file.exists()) return null
        return runCatching { DepthScene.fromJson(file.readText()) }.getOrNull()
    }

    private fun storeSceneJson(scene: DepthScene, json: String) {
        val file = sceneJsonFile(scene.id)
        file.parentFile?.mkdirs()
        file.writeText(json)
    }

    private fun sceneJsonFile(sceneId: String): File {
        return File(context.filesDir, "wallpapers/$sceneId/scene.json")
    }

    /**
     * Everything the app has downloaded, newest first with whatever is applied pinned to the top.
     * Backs the saved-wallpapers sheet, which is the only way a user can reclaim this space short of
     * clearing app data - `pruneCachedPacks` alone caps the cache but never lets them choose what goes.
     */
    fun listCachedWallpapers(): List<CachedWallpaper> {
        val appliedId = prefs.getString(KEY_ACTIVE_SCENE_ID, null)
        val pendingId = prefs.getString(KEY_PENDING_SCENE_ID, null)
        val root = File(context.filesDir, "wallpapers")
        return root.listFiles().orEmpty()
            .filter { it.isDirectory }
            .map { dir ->
                val stored = loadStoredScene(dir.name)
                CachedWallpaper(
                    id = dir.name,
                    title = stored?.title?.takeIf { it.isNotBlank() } ?: prettifyId(dir.name),
                    sizeBytes = directorySize(dir),
                    savedAt = dir.lastModified(),
                    isApplied = dir.name == appliedId,
                    isPending = dir.name == pendingId,
                    thumbnail = thumbnailAsset(dir)
                )
            }
            .sortedWith(compareByDescending<CachedWallpaper> { it.isApplied }.thenByDescending { it.savedAt })
    }

    /**
     * Re-applies a pack that is already on disk. The download path exists only to fill the cache, so
     * a saved wallpaper needs no network and no progress UI: mark it pending and the wallpaper
     * service picks it up the moment the user confirms in the system picker, exactly as it does
     * after a fresh download.
     *
     * @return the scene, or null if the pack directory is gone or its scene.json will not parse -
     *   in which case the caller must not open the picker on a wallpaper that cannot be drawn.
     */
    fun applyCachedWallpaper(id: String): DepthScene? {
        val scene = loadStoredScene(id) ?: return null
        markScenePending(scene)
        return scene
    }

    /**
     * Removes a pack and any pointer still aimed at it. Dropping the pointers matters: a scene id
     * left in preferences with no files behind it makes `loadCachedOrBundled` fall through to the
     * stale inline scene JSON from the pre-per-pack-directory builds, so the wallpaper would keep
     * claiming a wallpaper the user just deleted.
     */
    fun deleteCachedWallpaper(id: String): Boolean {
        val dir = File(File(context.filesDir, "wallpapers"), id)
        // The id comes off a directory listing, but a separator here would still escape the cache root.
        if (id.isBlank() || id.contains('/') || id.contains("..") || !dir.isDirectory) return false
        if (!dir.deleteRecursively()) return false
        val edit = prefs.edit()
        if (prefs.getString(KEY_ACTIVE_SCENE_ID, null) == id) {
            edit.remove(KEY_ACTIVE_SCENE_ID)
                .remove(KEY_SCENE_ID)
                .remove(KEY_SCENE_TITLE)
                .remove(KEY_SCENE_JSON)
                .remove(KEY_FETCHED_AT)
        }
        if (prefs.getString(KEY_PENDING_SCENE_ID, null) == id) {
            edit.remove(KEY_PENDING_SCENE_ID)
                .remove(KEY_PENDING_SCENE_TITLE)
                .remove(KEY_PENDING_AT)
        }
        edit.apply()
        return true
    }

    /**
     * @param keepApplied leaves the wallpaper currently on the home screen alone, so a bulk clear
     *   never blanks the device back to the bundled sample as a side effect.
     * @return how many packs were actually removed.
     */
    fun deleteAllCachedWallpapers(keepApplied: Boolean): Int {
        return listCachedWallpapers()
            .filterNot { keepApplied && it.isApplied }
            .count { deleteCachedWallpaper(it.id) }
    }

    private fun thumbnailAsset(packDir: File): File? {
        return File(packDir, "assets").listFiles().orEmpty()
            .filter { it.isFile && it.extension.lowercase() in THUMBNAIL_EXTENSIONS }
            // The biggest layer is the full-frame background; the small ones are cutouts that read as
            // fragments at thumbnail size.
            .maxByOrNull { it.length() }
    }

    private fun directorySize(dir: File): Long =
        dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    private fun prettifyId(id: String): String =
        id.split('-', '_', ' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { word -> word.replaceFirstChar { it.titlecase() } }
            .ifBlank { id }

    fun loadCachedGallery(): List<WallpaperPack> {
        val cached = prefs.getString(KEY_GALLERY_JSON, null) ?: return emptyList()
        return runCatching { parseGallery(cached) }.getOrDefault(emptyList())
    }

    fun fetchGallery(): List<WallpaperPack> {
        val json = httpGetText("${BuildConfig.API_BASE_URL.trimEnd('/')}/wallpaper-api/gallery")
        val fresh = parseGallery(json)
        // A successful refresh is authoritative. The API already filters unpublished/hidden packs,
        // so merging older cached packs back in would resurrect wallpapers hidden from the gallery.
        prefs.edit()
            .putString(KEY_GALLERY_JSON, galleryToJson(fresh))
            .putLong(KEY_GALLERY_FETCHED_AT, System.currentTimeMillis())
            .apply()
        return fresh
    }

    /**
     * The gallery only turns over as new wallpapers are published, so a launch inside this window
     * renders from the cached listing without touching the network. Pull to refresh and the refresh
     * menu item always go to the server.
     */
    fun isGalleryCacheFresh(): Boolean {
        val fetchedAt = prefs.getLong(KEY_GALLERY_FETCHED_AT, 0L)
        if (fetchedAt <= 0L) return false
        return System.currentTimeMillis() - fetchedAt in 0 until GALLERY_TTL_MS
    }

    private fun parseGallery(json: String): List<WallpaperPack> {
        val arr = JSONArray(json)
        return buildList {
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                add(
                    WallpaperPack(
                        id = item.optString("id"),
                        code = item.optString("code", item.optString("id")),
                        title = item.optString("title", item.optString("id")),
                        category = item.optString("category", "other").ifBlank { "other" },
                        source = item.optString("source", "unknown"),
                        // Falls back to the shape the app inferred before the field existed, so a
                        // response from an older server still classifies correctly.
                        kind = item.optString("kind").ifBlank {
                            if (item.optJSONArray("animatedLayers")?.length() ?: 0 > 0) "video" else "parallax"
                        },
                        publishedAt = item.optString("publishedAt").ifBlank { null },
                        previewUrl = item.optString("previewUrl"),
                        sceneUrl = item.optString("sceneUrl"),
                        viewCount = item.optInt("viewCount", item.optInt("views", 0)),
                        likeCount = item.optInt("likeCount", item.optInt("likes", 0)),
                        viewUserCount = item.optInt("viewUserCount", 0),
                        likeUserCount = item.optInt("likeUserCount", 0)
                    )
                )
            }
        }
    }

    private fun galleryToJson(packs: List<WallpaperPack>): String {
        val arr = JSONArray()
        for (p in packs) arr.put(JSONObject().apply {
            put("id", p.id); put("code", p.code); put("title", p.title); put("source", p.source)
            // Cached too, or a pack read back from disk offline loses its kind and renders as the
            // wrong sort of wallpaper.
            put("kind", p.kind)
            put("category", p.category)
            put("publishedAt", p.publishedAt ?: ""); put("previewUrl", p.previewUrl); put("sceneUrl", p.sceneUrl)
            put("viewCount", p.viewCount); put("likeCount", p.likeCount)
            put("viewUserCount", p.viewUserCount); put("likeUserCount", p.likeUserCount)
        })
        return arr.toString()
    }

    fun fetchPackByCode(code: String): WallpaperPack {
        val clean = code.trim()
        val json = httpGetText("${BuildConfig.API_BASE_URL.trimEnd('/')}/wallpaper-api/wallpaper-code/${java.net.URLEncoder.encode(clean, "UTF-8")}")
        val item = org.json.JSONObject(json)
        return WallpaperPack(
            id = item.optString("id"),
            code = item.optString("code", item.optString("id")),
            title = item.optString("title", item.optString("id")),
            category = item.optString("category", "other").ifBlank { "other" },
            source = item.optString("source", "unknown"),
            kind = item.optString("kind").ifBlank { "parallax" },
            publishedAt = item.optString("publishedAt").ifBlank { null },
            previewUrl = item.optString("previewUrl"),
            sceneUrl = item.optString("sceneUrl"),
            viewCount = item.optInt("viewCount", item.optInt("views", 0)),
            likeCount = item.optInt("likeCount", item.optInt("likes", 0)),
            viewUserCount = item.optInt("viewUserCount", 0),
            likeUserCount = item.optInt("likeUserCount", 0)
        )
    }

    fun fetchPackCategories(): List<WallpaperCategory> {
        val json = httpGetText("${BuildConfig.API_BASE_URL.trimEnd('/')}/wallpaper-api/pack-categories")
        val parsed = parseCategories(json)
        if (parsed.isNotEmpty()) prefs.edit().putString(KEY_CATEGORIES_JSON, json).apply()
        return parsed
    }

    fun loadCachedCategories(): List<WallpaperCategory> {
        val cached = prefs.getString(KEY_CATEGORIES_JSON, null) ?: return emptyList()
        return runCatching { parseCategories(cached) }.getOrDefault(emptyList())
    }

    private fun parseCategories(json: String): List<WallpaperCategory> {
        val arr = JSONArray(json)
        return buildList {
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                val slug = item.optString("slug")
                if (slug.isNotBlank()) {
                    add(WallpaperCategory(slug, item.optString("title", WallpaperCategory.titleFor(slug)), item.optInt("count", 0)))
                }
            }
        }
    }

    fun loadFavoriteIds(): Set<String> {
        return prefs.getStringSet(KEY_FAVORITES, emptySet())?.toSet().orEmpty()
    }

    fun isFavorite(packId: String): Boolean = loadFavoriteIds().contains(packId)

    fun setFavorite(packId: String, liked: Boolean) {
        val next = loadFavoriteIds().toMutableSet()
        if (liked) next.add(packId) else next.remove(packId)
        prefs.edit().putStringSet(KEY_FAVORITES, next).apply()
        runCatching { httpPostJson("${BuildConfig.API_BASE_URL.trimEnd('/')}/wallpaper-api/packs/${java.net.URLEncoder.encode(packId, "UTF-8")}/like", statPayload(liked = liked)) }
    }

    fun recordPackView(packId: String) {
        runCatching { httpPostJson("${BuildConfig.API_BASE_URL.trimEnd('/')}/wallpaper-api/packs/${java.net.URLEncoder.encode(packId, "UTF-8")}/view", statPayload()) }
    }

    private fun statPayload(liked: Boolean? = null): String {
        return JSONObject().apply {
            put("installationId", installationId())
            if (liked != null) put("liked", liked)
        }.toString()
    }

    private fun installationId(): String {
        val existing = prefs.getString(KEY_INSTALLATION_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val fresh = java.util.UUID.randomUUID().toString()
        prefs.edit().putString(KEY_INSTALLATION_ID, fresh).apply()
        return fresh
    }

    fun absoluteUrl(pathOrUrl: String): String {
        if (pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://")) return pathOrUrl
        val api = BuildConfig.API_BASE_URL.trimEnd('/')
        val origin = api.removeSuffix("/agent")
        return if (pathOrUrl.startsWith("/agent/")) origin + pathOrUrl else "$api/${pathOrUrl.trimStart('/')}"
    }

    private fun resolveAssetUrl(sceneUrl: String, asset: String): String {
        if (asset.startsWith("http://") || asset.startsWith("https://")) return asset
        val base = if (sceneUrl.endsWith(".json")) sceneUrl.substringBeforeLast('/') else sceneUrl.trimEnd('/')
        return "$base/$asset"
    }

    /**
     * What the app presents on every request.
     *
     * The build key identifies the BUILD and is the same on every phone running it, so on its own
     * it can only ever be revoked by locking out everyone. The bearer token identifies THIS
     * INSTALL, which is what makes a single abusive user revocable without touching anyone else.
     *
     * Both go on the wire. The token is the one that matters, but the build key has to stay for
     * now: it is what an install presents before it has minted anything, and it keeps requests
     * working if a mint fails while the phone is offline.
     *
     * @param includeToken false only for the mint request itself, which cannot wait on the token
     *   it is in the middle of fetching.
     */
    private fun HttpURLConnection.withClientAuth(includeToken: Boolean = true): HttpURLConnection = apply {
        val key = BuildConfig.CLIENT_API_KEY
        // An empty key sends no header rather than an empty one, so the server counts the request
        // as unkeyed instead of as a failed match.
        if (key.isNotBlank()) setRequestProperty("X-Api-Key", key)
        if (includeToken) currentToken()?.let { setRequestProperty("Authorization", "Bearer $it") }
        // What the server needs to decide whether this build is still allowed to talk to it.
        setRequestProperty("X-App-Version", BuildConfig.VERSION_CODE.toString())
        setRequestProperty("X-App-Platform", "android")
    }

    /**
     * A usable token, minting one if the stored token is missing or close to expiry.
     *
     * Synchronized because the gallery fans out several requests at once on a cold start, and
     * without it every one of them would mint its own token on first launch.
     *
     * Returns the stale token rather than null when minting fails: an expiring token still
     * verifies, and a phone that is offline or hitting a wobbly server should keep working on what
     * it has rather than drop to build-key-only auth.
     */
    @Synchronized
    private fun currentToken(): String? {
        val stored = prefs.getString(KEY_CLIENT_TOKEN, null)
        val expiresAt = prefs.getLong(KEY_CLIENT_TOKEN_EXPIRES_AT, 0L)
        if (!stored.isNullOrBlank() && expiresAt - System.currentTimeMillis() > TOKEN_REFRESH_MARGIN_MS) return stored
        return runCatching { mintClientToken() }.getOrNull() ?: stored
    }

    /**
     * Headers for callers that do their own HTTP -- Coil's preview loader, which is the bulk of the
     * app's requests by count. Without this those requests would be the only ones carrying no
     * install identity, which would leave per-install rate limiting blind to most of the traffic.
     */
    fun clientAuthHeaders(): Map<String, String> = buildMap {
        val key = BuildConfig.CLIENT_API_KEY
        if (key.isNotBlank()) put("X-Api-Key", key)
        currentToken()?.let { put("Authorization", "Bearer $it") }
    }

    private fun mintClientToken(): String? {
        if (BuildConfig.CLIENT_API_KEY.isBlank()) return null
        val payload = JSONObject().apply {
            put("installationId", installationId())
            put("platform", "android")
        }.toString()
        val response = httpPostJson(
            "${BuildConfig.API_BASE_URL.trimEnd('/')}/wallpaper-api/client-token",
            payload,
            includeToken = false
        )
        val token = JSONObject(response).optString("token").takeIf { it.isNotBlank() } ?: return null
        val expiresAt = runCatching {
            java.time.Instant.parse(JSONObject(response).optString("expiresAt")).toEpochMilli()
        }.getOrDefault(System.currentTimeMillis() + TOKEN_FALLBACK_TTL_MS)
        prefs.edit()
            .putString(KEY_CLIENT_TOKEN, token)
            .putLong(KEY_CLIENT_TOKEN_EXPIRES_AT, expiresAt)
            .apply()
        return token
    }

    /**
     * A rejected token is not worth keeping: it has been revoked, or it outlived a key rotation.
     * Dropping it means the next request mints a fresh one instead of replaying the dead one.
     */
    private fun forgetToken() {
        prefs.edit().remove(KEY_CLIENT_TOKEN).remove(KEY_CLIENT_TOKEN_EXPIRES_AT).apply()
    }

    /**
     * A 401 here is not "server down" -- it is this build being older than the server's enforcement
     * cutoff, which no amount of retrying fixes. Says so, because the generic failure text sends
     * users to check their connection instead of the Play Store.
     */
    /**
     * @param body the error response, which carries the update notice when there is one. Read
     *   before throwing because the connection's error stream is gone once this returns.
     */
    private fun failureFor(code: Int, body: String?): Nothing {
        val update = body?.let { parseUpdateRequired(it) }
        if (update != null) throw update
        when (code) {
            401, 403 -> {
                forgetToken()
                error("This version of the app is no longer supported. Please update from the Play Store.")
            }
            else -> error("HTTP $code")
        }
    }

    private fun parseUpdateRequired(body: String): UpdateRequiredException? {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (json.optString("error") != "update_required") return null
        return UpdateRequiredException(
            message = json.optString("message").ifBlank { "Please update to continue." },
            storeUrl = json.optString("storeUrl").ifBlank { null }
        )
    }

    /** Reads an error body without letting a failure to read it mask the real status code. */
    private fun errorBody(conn: HttpURLConnection): String? =
        runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull()

    private fun httpGetText(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 12000
            setRequestProperty("Accept", "application/json")
        }.withClientAuth()
        try {
            val code = conn.responseCode
            if (code !in 200..299) failureFor(code, errorBody(conn))
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpDownload(url: String, file: File) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 20000
        }.withClientAuth()
        try {
            val code = conn.responseCode
            if (code !in 200..299) failureFor(code, errorBody(conn))
            file.parentFile?.mkdirs()
            file.outputStream().use { out -> conn.inputStream.use { input -> input.copyTo(out) } }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPostJson(url: String, json: String, includeToken: Boolean = true): String {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8000
            readTimeout = 12000
            doOutput = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Content-Length", bytes.size.toString())
        }.withClientAuth(includeToken)
        try {
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (code !in 200..299) failureFor(code, errorBody(conn))
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val KEY_SCENE_JSON = "scene_json"
        private const val KEY_SCENE_TITLE = "scene_title"
        private const val KEY_SCENE_ID = "scene_id"
        private const val KEY_FETCHED_AT = "fetched_at"
        private const val KEY_GALLERY_JSON = "gallery_json"
        private const val KEY_GALLERY_FETCHED_AT = "gallery_fetched_at"
        private const val KEY_CATEGORIES_JSON = "categories_json"
        private const val GALLERY_TTL_MS = 6L * 60 * 60 * 1000
        private const val KEY_ACTIVE_SCENE_ID = "active_scene_id"
        private const val KEY_PENDING_SCENE_ID = "pending_scene_id"
        private const val KEY_PENDING_SCENE_TITLE = "pending_scene_title"
        private const val KEY_PENDING_AT = "pending_at"
        private const val KEY_INSTALLATION_ID = "installation_id"
        private const val KEY_FAVORITES = "favorites"
        private const val KEY_CLIENT_TOKEN = "client_token"
        private const val KEY_CLIENT_TOKEN_EXPIRES_AT = "client_token_expires_at"
        /** Refresh this far ahead of expiry so a token never dies mid-session. */
        private const val TOKEN_REFRESH_MARGIN_MS = 3L * 24 * 60 * 60 * 1000
        /** Only used if the server's expiresAt will not parse; deliberately shorter than the real TTL. */
        private const val TOKEN_FALLBACK_TTL_MS = 7L * 24 * 60 * 60 * 1000
        private const val MAX_CACHED_PACKS = 8
        private val THUMBNAIL_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")
    }
}
