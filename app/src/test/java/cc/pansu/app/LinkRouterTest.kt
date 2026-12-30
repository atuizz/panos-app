package cc.pansu.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkRouterTest {
    @Test
    fun internalPanosPagesStayInWebView() {
        assertEquals(RouteAction.LOAD_IN_WEBVIEW, LinkRouter.classify("https://pansu.cc/"))
        assertEquals(RouteAction.LOAD_IN_WEBVIEW, LinkRouter.classify("https://pansu.cc/trending?filter=anime"))
        assertEquals(RouteAction.LOAD_IN_WEBVIEW, LinkRouter.classify("https://www.pansu.cc/e/ent_an_123"))
        assertTrue(LinkRouter.isSafeInternalTarget("https://pansu.cc/s/JyPvX9Z0nn"))
    }

    @Test
    fun netdiskShareDomainsAndSchemesHandOffExternally() {
        val externalUrls = listOf(
            "https://pan.quark.cn/s/abc123456",
            "https://pan.baidu.com/s/1xyz789",
            "https://www.alipan.com/s/test123",
            "https://drive.uc.cn/s/abc123",
            "https://pan.xunlei.com/s/test",
            "https://115cdn.com/s/sw123",
            "https://www.123pan.com/s/abc",
            "https://cloud.189.cn/t/abc",
            "https://caiyun.139.com/m/i?abc",
            "https://wwa.lanzouy.com/abc",
            "quark://open?url=https://pan.quark.cn/s/abc",
            "baidunetdisk://wap/home",
            "aliyundrive://share",
            "thunder://QUFodHRw",
            "https://pansu.cc/panos-helper.user.js",
        )
        for (url in externalUrls) {
            assertEquals("Expected external handoff for $url", RouteAction.OPEN_EXTERNAL_APP, LinkRouter.classify(url))
        }
        assertEquals(RouteAction.OPEN_INTENT_URI, LinkRouter.classify("intent://share#Intent;scheme=quark;end"))
    }

    @Test
    fun dangerousAndUnknownSchemesAreBlocked() {
        assertEquals(RouteAction.BLOCK, LinkRouter.classify("javascript:alert(1)"))
        assertEquals(RouteAction.BLOCK, LinkRouter.classify("file:///etc/passwd"))
        assertEquals(RouteAction.BLOCK, LinkRouter.classify("content://com.example/secret"))
        assertEquals(RouteAction.BLOCK, LinkRouter.classify("data:text/html,<h1>x</h1>"))
        assertEquals(RouteAction.BLOCK, LinkRouter.classify(""))
        assertFalse(LinkRouter.isSafeInternalTarget("http://pansu.cc/"))
        assertFalse(LinkRouter.isSafeInternalTarget("https://evil.example/"))
    }

    @Test
    fun extractsNetdiskSharePasswordAndIgnoresUnrelatedUrls() {
        assertEquals("a1b2", LinkRouter.extractSharePassword("https://pan.baidu.com/s/1abc123?pwd=a1b2"))
        assertEquals("9x8y", LinkRouter.extractSharePassword("https://pan.quark.cn/s/abcdef12?code=9x8y&from=panos"))
        assertEquals("lz66", LinkRouter.extractSharePassword("https://www.lanzn.com/iTest123#lz66"))
        assertEquals(null, LinkRouter.extractSharePassword("https://pan.quark.cn/s/abcdef12"))
        assertEquals(null, LinkRouter.extractSharePassword("https://example.com/?pwd=1234"))
        assertEquals(null, LinkRouter.extractSharePassword("https://pan.baidu.com/s/1abc?pwd=too_long_invalid_token_12345"))
    }

    @Test
    fun buildsSearchUrlFromSharedTextSafely() {
        assertEquals(
            "https://pansu.cc/s/JyPvX9Z0nn",
            LinkRouter.buildSearchUrlFromSharedText("看看这个资源 https://pansu.cc/s/JyPvX9Z0nn。"),
        )
        assertEquals(
            "https://pansu.cc/?q=%E6%B2%99%E4%B8%982%204K&source=android-share",
            LinkRouter.buildSearchUrlFromSharedText("《沙丘2 4K》\nhttps://v.douyin.com/abc123"),
        )
        assertEquals(null, LinkRouter.buildSearchUrlFromSharedText("   "))
        assertEquals(null, LinkRouter.buildSearchUrlFromSharedText("https://v.douyin.com/only-link"))
    }
}
