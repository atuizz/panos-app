package cc.pansu.app

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

data class ReleaseInfo(
    val versionTag: String,
    val downloadUrl: String,
)

/**
 * Lightweight, store-free update checker backed by GitHub Releases API.
 * Throttled to at most once every 12 hours; silently no-ops when offline.
 */
object UpdateChecker {
    private const val PREF_NAME = "panos_update_prefs"
    private const val KEY_LAST_CHECK = "last_check_ms"
    private const val CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L
    private val executor = Executors.newSingleThreadExecutor()

    fun checkIfDue(context: Context, currentVersion: String, onAvailable: (ReleaseInfo) -> Unit) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = prefs.getLong(KEY_LAST_CHECK, 0L)
        if (now - last < CHECK_INTERVAL_MS) return
        prefs.edit().putLong(KEY_LAST_CHECK, now).apply()

        executor.execute {
            val info = fetchLatestRelease(currentVersion)
            if (info != null) {
                onAvailable(info)
            }
        }
    }

    private fun fetchLatestRelease(currentVersion: String): ReleaseInfo? {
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
