package xyz.abhinava.depthwallpaper.data

data class WallpaperPack(
    val id: String,
    val code: String,
    val title: String,
    val category: String = "other",
    val source: String,
    /**
     * What this pack IS to render: "parallax" (still layers moved by the gyroscope) or "video" (a
     * looping mp4). Served by the API since 2026-09-06.
     *
     * Defaults to "parallax" rather than to empty, because a build that reads a response from an
     * older server must still render something. `SceneRepository.parseGallery` fills the gap the
     * other way where it can: an older response with no `kind` is classified from `animatedLayers`,
     * which is how the app told the two apart before this field existed.
     *
     * Do NOT switch on `source`: that is free-text provenance with five values already in the wild
     * and a new one each time the pipeline changes.
     */
    val kind: String = "parallax",
    val publishedAt: String?,
    val previewUrl: String,
    val sceneUrl: String,
    val viewCount: Int = 0,
    val likeCount: Int = 0,
    val viewUserCount: Int = 0,
    val likeUserCount: Int = 0
)
