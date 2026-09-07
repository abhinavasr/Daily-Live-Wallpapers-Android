package xyz.abhinava.depthwallpaper.data

import java.io.File

/**
 * A wallpaper pack sitting on disk under `filesDir/wallpapers/<id>`. Read straight off the
 * filesystem rather than from a parallel index in preferences: the directories are the only record
 * of what is actually cached, and an index would drift from them the moment a download failed
 * halfway or a prune ran.
 */
data class CachedWallpaper(
    val id: String,
    val title: String,
    val sizeBytes: Long,
    val savedAt: Long,
    /** Currently drawn by the live wallpaper service. Deleting it drops back to the bundled sample. */
    val isApplied: Boolean,
    /** Downloaded and waiting for the user to confirm it in the system wallpaper picker. */
    val isPending: Boolean,
    val thumbnail: File?
)
