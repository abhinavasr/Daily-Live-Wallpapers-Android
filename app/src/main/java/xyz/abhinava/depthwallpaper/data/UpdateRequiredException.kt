package xyz.abhinava.depthwallpaper.data

/**
 * The server has retired this build. Distinct from every other failure because it is the one the
 * user can actually do something about, and because retrying will never clear it -- the generic
 * "check your connection" treatment would send people to their wifi settings forever.
 */
class UpdateRequiredException(
    override val message: String,
    val storeUrl: String?
) : RuntimeException(message)
