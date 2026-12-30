package cc.pansu.app

import java.net.URI
import java.net.URLEncoder
import java.util.Locale

enum class RouteAction {
    LOAD_IN_WEBVIEW,
    OPEN_EXTERNAL_APP,
    OPEN_INTENT_URI,
    BLOCK,
}

/**
 * Pure JVM URL router separating PanOS first-party navigation from external
 * netdisk share handoffs and custom app deep-link schemes.
 */
object LinkRouter {
    private val INTERNAL_HOSTS = setOf(
        "pansu.cc",
        "www.pansu.cc",
    )

    private val BLOCKED_SCHEMES = setOf(
        "file",
        "javascript",
        "data",
        "content",
        "vbscript",
    )

    private val ALLOWED_APP_SCHEMES = setOf(
        "quark",
        "baidunetdisk",
        "bdnetdisk",
        "aliyundrive",
        "alipan",
        "ucdisk",
        "ucbrowser",
        "thunder",
        "xunlei",
        "pan115",
        "cloud189",
        "caiyun",
        "mcloud",
        "lanzou",
        "mailto",
        "tel",
        "tg",
    )

    private val EXTERNAL_PATHS_ON_INTERNAL_HOST = setOf(
        "/panos-ios.mobileconfig",
        "/panos-helper.user.js",
    )

    fun classify(rawUrl: String?): RouteAction {
        val url = rawUrl?.trim().orEmpty()
        if (url.isEmpty()) return RouteAction.BLOCK

        val lower = url.lowercase(Locale.ROOT)
        if (lower.startsWith("intent://")) {
            return RouteAction.OPEN_INTENT_URI
        }

        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return RouteAction.BLOCK
        }

        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (scheme.isEmpty() || scheme in BLOCKED_SCHEMES) {
            return RouteAction.BLOCK
        }

        if (scheme == "https" || scheme == "http") {
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            if (host.isEmpty()) return RouteAction.BLOCK
            if (host in INTERNAL_HOSTS) {
                val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
                if (path in EXTERNAL_PATHS_ON_INTERNAL_HOST) {
                    return RouteAction.OPEN_EXTERNAL_APP
                }
                return RouteAction.LOAD_IN_WEBVIEW
            }
            // Any third-party HTTP(S) host (Quark, Baidu, Aliyun, UC, 115, Xunlei, 123Pan,
            // Tianyi, Caiyun, Lanzou, Guangya, GitHub, Telegram, Douban, etc.) hands off to
            // Android App Links / system browser so installed netdisk Apps wake up directly.
            return RouteAction.OPEN_EXTERNAL_APP
        }

        return if (scheme in ALLOWED_APP_SCHEMES) {
            RouteAction.OPEN_EXTERNAL_APP
        } else {
            RouteAction.BLOCK
        }
    }

    private val NETDISK_HOST_KEYWORDS = listOf(
        "pan.baidu.com",
        "yun.baidu.com",
        "pan.quark.cn",
        "alipan.com",
        "aliyundrive.com",
        "drive.uc.cn",
        "fast.uc.cn",
        "123pan.",
        "123684.com",
        "123865.com",
        "123912.com",
        "123952.com",
        "pan.xunlei.com",
        "115.com",
        "115cdn.com",
        "anxia.com",
        "cloud.189.cn",
        "yun.139.com",
        "caiyun.139.com",
        "lanzou",
        "lanzn.com",
        "guangyapan.com",
    )

    private val PWD_QUERY_KEYS = setOf("pwd", "passcode", "code", "password")

    private val URL_STRIP_REGEX = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val SHARE_PWD_VALUE_REGEX = Regex("^[A-Za-z0-9]{3,12}$")

    fun isSafeInternalTarget(rawUrl: String?): Boolean {
        val url = rawUrl?.trim().orEmpty()
        if (!url.startsWith("https://", ignoreCase = true)) return false
        return classify(url) == RouteAction.LOAD_IN_WEBVIEW
    }

    /**
     * Extracts a clean share password from supported netdisk share URLs (e.g. `?pwd=abcd`)
     * so the Android app can pre-copy it to clipboard before handing off to the netdisk app.
     */
    fun extractSharePassword(rawUrl: String?): String? {
        val url = rawUrl?.trim().orEmpty()
        if (url.isEmpty()) return null
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return null
        }
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (host.isEmpty() || NETDISK_HOST_KEYWORDS.none { host.contains(it) }) {
            return null
        }
        val query = uri.rawQuery.orEmpty()
        if (query.isNotEmpty()) {
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val key = pair.substring(0, eq).trim().lowercase(Locale.ROOT)
                val value = pair.substring(eq + 1).trim()
                if (key in PWD_QUERY_KEYS && SHARE_PWD_VALUE_REGEX.matches(value)) {
                    return value
                }
            }
        }
        val fragment = uri.rawFragment.orEmpty().trim()
        if (fragment.length == 4 && SHARE_PWD_VALUE_REGEX.matches(fragment)) {
            return fragment
        }
        return null
    }

    /**
     * Converts text shared from other apps (e.g. Douyin / Xiaohongshu / WeChat) into
     * a direct PanOS search URL, or returns the internal pansu.cc link directly if present.
     */
    fun buildSearchUrlFromSharedText(rawText: String?, primaryOrigin: String = "https://pansu.cc"): String? {
        val trimmed = rawText?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        // If the user shared an internal pansu.cc link directly, open it as-is.
        val matchedUrl = URL_STRIP_REGEX.find(trimmed)?.value?.trimEnd('.', ',', ';', ')', ']', '】', '。', '，')
        if (matchedUrl != null && isSafeInternalTarget(matchedUrl)) {
            return matchedUrl
        }

        // Otherwise strip embedded URLs/noise and keep a clean concise search query.
        val cleaned = URL_STRIP_REGEX.replace(trimmed, " ")
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('「', '」', '《', '》', '【', '】', '"', '\'', '“', '”', '#')
            .take(64)
            .trim()
        if (cleaned.isEmpty()) return null
        val encoded = URLEncoder.encode(cleaned, "UTF-8").replace("+", "%20")
        return "${primaryOrigin.trimEnd('/')}/?q=$encoded&source=android-share"
    }
}
