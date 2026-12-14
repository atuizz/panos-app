<div align="center">

# 盘枢 PanOS — 安卓轻量客户端

[![Build & Release](https://github.com/atuizz/panos-app/actions/workflows/release.yml/badge.svg)](https://github.com/atuizz/panos-app/actions/workflows/release.yml)
[![Latest Release](https://img.shields.io/github/v/release/atuizz/panos-app?style=flat&color=141413&labelColor=52524E)](https://github.com/atuizz/panos-app/releases/latest)
[![Android](https://img.shields.io/badge/Android-7.0%2B%20%C2%B7%20HarmonyOS%202--4-141413?style=flat&labelColor=52524E)](https://github.com/atuizz/panos-app/releases/latest)
[![License](https://img.shields.io/badge/License-MIT-141413?style=flat&labelColor=52524E)](./LICENSE)

<p>
  <a href="https://github.com/atuizz/panos-app/releases/latest/download/PanOS-latest.apk"><strong>下载最新 APK</strong></a> ·
  <a href="https://pansu.cc/app">全端安装页 (iOS / 安卓 / 鸿蒙)</a> ·
  <a href="https://pansu.cc">盘枢官网</a> ·
  <a href="https://github.com/atuizz/panos-mcp">MCP &amp; Agent Skill</a>
</p>

</div>

**盘枢 PanOS 安卓版（`cc.pansu.app`）** 是 [盘枢（pansu.cc）](https://pansu.cc) 官方开源的极轻纯 Kotlin 原生安卓客户端（无广告、不申请多余敏感权限、R8 裁剪体积约 2–3 MB，支持 Android 7.0+ 及鸿蒙 HarmonyOS 2 / 3 / 4）。

## 核心特性

- **丝滑唤起本机网盘 App**：智能分流 `pansu.cc` 站内导航与外链，自动将夸克、百度、阿里、UC、迅雷、115、123、天翼、移动、蓝奏、光鸭分享链接与自定义协议交由系统拉起已安装的网盘 App（未安装时平滑回退默认浏览器）。
- **沉浸全屏与深浅联动**：无浏览器地址栏遮挡，全面屏安全区与系统深浅状态栏同步联动。
- **原生交互习惯**：完整 WebView 返回栈 + 首页双击返回退出 + 仅顶部触发下拉刷新 + STRM / M3U 文件直入系统下载管理器。
- **零商店更新**：每 12 小时静默检查一次 GitHub Releases 新版并弹窗提示，支持原位覆盖升级（固定签名证书）。
- **最小权限原则**：仅声明 `INTERNET` 与 `ACCESS_NETWORK_STATE`，不申请定位、通讯录、相册或后台自启权限；禁止明文 HTTP 流量。

## 安装说明

1. 直接下载最新签名包：[PanOS-latest.apk](https://github.com/atuizz/panos-app/releases/latest/download/PanOS-latest.apk)（可在 [Releases](https://github.com/atuizz/panos-app/releases) 核对 `SHA256SUMS.txt`）。
2. 华为 / 小米 / OPPO / vivo 等系统首次安装非应用商店 APK 时会提示「未经过商店安全检测」或「纯净模式」，选择允许/仍要安装即可。
3. **iOS 与纯血鸿蒙 5+（HarmonyOS NEXT）用户**：请访问 [https://pansu.cc/app](https://pansu.cc/app) 使用 Safari / 华为浏览器添加到主屏幕，或下载 iOS 全屏描述文件。

## 本地与云端构建

所有正式 APK 均由本仓库 [release.yml](./.github/workflows/release.yml) 在 GitHub Actions 公开环境中编译并经 `apksigner` 校验签名后自动发布。

```bash
# 运行纯 JVM 路由与版本比较单元测试
gradle testDebugUnitTest

# 构建本地调试包（无需发布密钥）
gradle assembleDebug
```

## 合规与协议

- 盘枢（[pansu.cc](https://pansu.cc)）仅提供中立的公开网盘元数据检索与目录索引服务，不存储、不分发任何文件本体；24 小时版权侵权下架通道：[https://pansu.cc/legal#dmca](https://pansu.cc/legal#dmca)。
- 开源协议：[MIT License](./LICENSE)。
