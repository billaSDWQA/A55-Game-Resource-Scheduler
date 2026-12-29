package dev.grs.a55

/** Pure event reducer so foreground transitions can be unit-tested without Android services. */
class ForegroundEventTracker {
    var activePackage: String? = null
        private set
    var lastEventTimestamp: Long = 0L
        private set

    fun onForeground(packageName: String, timestamp: Long) {
        if (packageName.isBlank() || timestamp < lastEventTimestamp) return
        activePackage = packageName
        lastEventTimestamp = timestamp
    }

    fun onBackground(packageName: String, timestamp: Long) {
        if (timestamp < lastEventTimestamp) return
        if (activePackage == packageName) activePackage = null
        lastEventTimestamp = timestamp
    }
}

object GameCategory {
    // android.content.pm.ApplicationInfo.CATEGORY_GAME
    const val GAME = 0
    fun isGame(category: Int): Boolean = category == GAME
}
