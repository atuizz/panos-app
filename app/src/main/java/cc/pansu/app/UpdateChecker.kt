package cc.pansu.app

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class ReleaseInfo(
    val versionTag: String,
    val downloadUrl: String,
    val notes: String = "",
)

/**
 * Dual-source, store-free update checker:
 * 1. Primary: first-party `https://dl.pansu.cc/downloads/latest.json` dialed via healthy edge IPs
 *    so mainland China users reliably receive updates without needing GitHub connectivity.
 * 2. Fallback: GitHub Releases API (`api.github.com/repos/atuizz/panos-app/releases/latest`).
 */
object UpdateChecker {
    private const val PREF_NAME = "panos_update_prefs"
    private const val KEY_LAST_CHECK = "last_check_ms"
    private const val CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L
    private const val PRIMARY_FEED_HOST = "dl.pansu.cc"
    private const val PRIMARY_FEED_PATH = "/downloads/latest.json"
    private const val PRIMARY_TIMEOUT_MS = 3000

    private val errorCheckAttempted = AtomicBoolean(false)

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "panos-update-check").apply { isDaemon = true }
    }

    fun checkIfDue(context: Context, currentVersion: String, onAvailable: (ReleaseInfo) -> Unit) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = prefs.getLong(KEY_LAST_CHECK, 0L)
        if (now - last < CHECK_INTERVAL_MS) return
        prefs.edit().putLong(KEY_LAST_CHECK, now).apply()

        executor.execute {
            val info = fetchLatestFromFirstParty(currentVersion)
                ?: fetchLatestFromGitHub(currentVersion)
            if (info != null) {
                onAvailable(info)
            }
        }
    }

    /**
     * Triggered once per process when the user hits the unrecoverable error screen so hotfix
     * releases can self-heal without waiting for the 12-hour interval.
     */
    fun checkOnErrorOnce(context: Context, currentVersion: String, onAvailable: (ReleaseInfo) -> Unit) {
        if (!errorCheckAttempted.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
        executor.execute {
            val info = fetchLatestFromFirstParty(currentVersion)
                ?: fetchLatestFromGitHub(currentVersion)
            if (info != null) {
                onAvailable(info)
            }
        }
    }

    internal fun parseFirstPartyMetadata(rawJson: String, currentVersion: String): ReleaseInfo? {
        return try {
            val json = JSONObject(rawJson)
            val rawVer = json.optString("version", "").trim()
            if (rawVer.isEmpty() || !VersionComparator.isNewer(rawVer, currentVersion)) return null
            val tag = if (rawVer.startsWith("v", ignoreCase = true)) rawVer else "v$rawVer"
            val apkUrl = json.optString("apk_url", "").trim()
            if (!apkUrl.startsWith("https://", ignoreCase = true)) return null
            val notes = json.optString("notes", "").trim()
            ReleaseInfo(versionTag = tag, downloadUrl = apkUrl, notes = notes)
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchLatestFromFirstParty(currentVersion: String): ReleaseInfo? {
        val candidates = EdgeTunnelManager.candidateEdgeIps(limit = 3)
        for (ip in candidates) {
            val body = EdgeNodePool.fetchTextViaEdgeIp(ip, PRIMARY_FEED_HOST, PRIMARY_FEED_PATH, PRIMARY_TIMEOUT_MS)
            if (!body.isNullOrBlank()) {
                val parsed = parseFirstPartyMetadata(body, currentVersion)
                if (parsed != null) return parsed
                // Valid JSON response already up-to-date: no need to hit GitHub.
                if (body.contains("\"version\"")) return null
            }
        }
        return null
    }

    private fun fetchLatestFromGitHub(currentVersion: String): ReleaseInfo? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(BuildConfig.UPDATE_API_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "PanosAndroid/$currentVersion (+https://pansu.cc)")
            }
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "").trim()
            if (!VersionComparator.isNewer(tag, currentVersion)) return null

            var apkUrl = json.optString("html_url", BuildConfig.RELEASES_PAGE_URL)
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val url = asset.optString("browser_download_url", "")
                    if (name.endsWith(".apk", ignoreCase = true) && url.startsWith("https://")) {
                        apkUrl = url
                        break
                    }
                }
            }
            ReleaseInfo(versionTag = tag, downloadUrl = apkUrl)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
