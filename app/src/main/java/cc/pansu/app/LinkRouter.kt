package cc.pansu.app

import java.net.URI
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

    fun isSafeInternalTarget(rawUrl: String?): Boolean {
        val url = rawUrl?.trim().orEmpty()
        if (!url.startsWith("https://", ignoreCase = true)) return false
        return classify(url) == RouteAction.LOAD_IN_WEBVIEW
    }
}
