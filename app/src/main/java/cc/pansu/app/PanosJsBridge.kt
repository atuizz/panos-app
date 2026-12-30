package cc.pansu.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.webkit.JavascriptInterface
import android.widget.Toast

/**
 * Minimal native bridge exposed to https://pansu.cc as `window.PanosApp`.
 */
class PanosJsBridge(
    private val activity: MainActivity,
) {
    @JavascriptInterface
    fun getVersion(): String = BuildConfig.VERSION_NAME

    @JavascriptInterface
    fun getActiveRoute(): String = EdgeTunnelManager.activeRouteSummary()

    @JavascriptInterface
    fun setTheme(dark: Boolean) {
        activity.runOnUiThread {
            activity.applySystemBarsTheme(dark)
        }
    }

    @JavascriptInterface
    fun copyText(text: String) {
        activity.runOnUiThread {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@runOnUiThread
            cm.setPrimaryClip(ClipData.newPlainText("PanOS", text))
            Toast.makeText(activity, R.string.copied_toast, Toast.LENGTH_SHORT).show()
        }
    }

    @JavascriptInterface
    fun openExternal(url: String) {
        activity.runOnUiThread {
            activity.openExternally(url)
        }
    }

    @JavascriptInterface
    fun shareText(title: String, text: String) {
        activity.runOnUiThread {
            activity.shareTextNatively(title, text)
        }
    }

    @JavascriptInterface
    fun hapticClick() {
        activity.runOnUiThread {
            activity.performHapticClick()
        }
    }

    @JavascriptInterface
    fun switchRouteAndReload() {
        activity.runOnUiThread {
            activity.switchRouteAndReload()
        }
    }
}
