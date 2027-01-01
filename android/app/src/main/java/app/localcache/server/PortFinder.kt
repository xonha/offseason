package app.localcache.server

object PortFinder {
    /** Never the official app's 7100: both can be installed side by side. */
    val candidates = listOf(7110, 7111, 7112, 8767, 11472, 8092)
}
