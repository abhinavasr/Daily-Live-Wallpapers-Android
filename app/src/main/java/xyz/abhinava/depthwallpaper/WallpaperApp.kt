package xyz.abhinava.depthwallpaper

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import okhttp3.OkHttpClient

/**
 * Gallery previews are the only large download the browser does, and Coil's default loader
 * revalidates every one of them against the server on each launch. An explicit disk cache that
 * ignores cache headers means a preview is downloaded once and read from disk after that.
 */
class WallpaperApp : Application(), ImageLoaderFactory {
    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("gallery_previews"))
                    .maxSizeBytes(PREVIEW_CACHE_BYTES)
                    .build()
            }
            .respectCacheHeaders(false)
            // Previews are fetched by Coil on its own client, not through SceneRepository, so
            // without this they would be the one part of the app's traffic carrying no client key
            // -- and they are the bulk of it by request count.
            .okHttpClient {
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val request = chain.request()
                        val key = BuildConfig.CLIENT_API_KEY
                        // Host-scoped on purpose: an interceptor that adds the header to every
                        // request would hand the key to any host a future image URL points at.
                        val mine = key.isNotBlank() && request.url.host.equals(apiHost, ignoreCase = true)
                        chain.proceed(
                            if (mine) request.newBuilder().header("X-Api-Key", key).build() else request
                        )
                    }
                    .build()
            }
            .build()
    }

    /** Host of API_BASE_URL, or empty if it will not parse -- in which case no request is ours. */
    private val apiHost: String by lazy {
        runCatching { java.net.URI(BuildConfig.API_BASE_URL).host.orEmpty() }.getOrDefault("")
    }

    private companion object {
        private const val PREVIEW_CACHE_BYTES = 192L * 1024 * 1024
    }
}
