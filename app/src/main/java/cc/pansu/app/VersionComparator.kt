package cc.pansu.app

/**
 * Pure semantic version comparator for GitHub Releases tags (e.g. "v1.0.2" vs "1.0.0").
 */
object VersionComparator {
    fun parse(raw: String?): List<Int>? {
        val cleaned = raw?.trim().orEmpty()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .trim()
        if (cleaned.isEmpty()) return null
        val parts = cleaned.split('.')
        if (parts.isEmpty() || parts.size > 4) return null
        val nums = ArrayList<Int>(parts.size)
        for (p in parts) {
            val n = p.toIntOrNull() ?: return null
            if (n < 0) return null
            nums.add(n)
        }
        return nums
    }

    fun isNewer(remoteTag: String?, currentVersion: String?): Boolean {
        val remote = parse(remoteTag) ?: return false
        val current = parse(currentVersion) ?: return false
        val maxLen = maxOf(remote.size, current.size)
        for (i in 0 until maxLen) {
            val r = remote.getOrElse(i) { 0 }
            val c = current.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }
}
