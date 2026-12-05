# DNSSwitch

> **完全免费 · 无任何广告 · 无任何追踪 · 传统 DNS 与 DoH / DoT 可同时启用的 Android 加密 DNS 客户端**

[![License: MIT-0](https://img.shields.io/badge/License-MIT--0-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Android%207.0%2B-brightgreen.svg)](https://www.android.com)
[![Language](https://img.shields.io/badge/Language-100%25%20Kotlin-purple.svg)](https://kotlinlang.org)
[![UI](https://img.shields.io/badge/UI-WebView%20%2B%20Material%20Design%203-orange.svg)](assets/www)

**语言切换 / Language：** 点击下方任意一行「▸」即可展开对应语言（默认中文）。

---

<details open>
<summary>🇨🇳 简体中文</summary>

## 一、当前安卓 DNS 工具的痛点

市面上的 DNS 切换 / 加密 DNS 应用，几乎都陷入「二选一」的尴尬局面：

| 工具类型 | 能做到 | 做不到 |
| --- | --- | --- |
| **支持自定义 DNS 地址的**（比如把 DNS 改成 `223.5.5.5`、自定义端口） | 自由填写你信任的传统 DNS 服务器 | ❌ 不支持 DoH / DoT 加密查询 |
| **支持 DoT / DoH 加密的** | 加密你的 DNS 查询，防窃听、防污染 | ❌ 不支持「自定义传统 DNS + DoH + DoT」三者同时开启、并行工作 |

带来的现实困境：

- 你想用自己信任的**传统 DNS**（运营商给的、某个公共 DNS、或带自定义端口的）？那基本就要和 DoH / DoT 加密说再见。
- 你想上 **DoH / DoT 加密**？那这类应用往往只允许你在它内置的寥寥几个服务器里挑，没法同时保留你自己的传统 DNS，更别说三者一起跑。

> **DNSSwitch 要解决的，正是这一个痛点：让「传统 DNS（UDP/TCP，端口可自定义）+ DoH + DoT」三者可以同时开启、并行工作，而不是二选一。**

---

## 二、功能简介（小白向）

### DNS 是什么？为什么要在意它？

每次你在手机上打开一个网站、用一个 App，系统都要先把「网址」翻译成「服务器 IP 地址」——这个翻译过程就叫 **DNS 查询**。默认情况下，这个查询是**明文**的，你的运营商、局域网里的人，理论上都能看到你访问了哪些网站。

**加密 DNS（DoH / DoT）** 就是把这段查询加密，别人看不到你在访问什么。而 **DNSSwitch** 就是一个让你在安卓上轻松用上加密 DNS 的小工具——而且它最特别的地方是：**你可以把传统 DNS 和加密 DNS 一起开着**。

### DNSSwitch 能做什么？

- **🌐 三条通道一起跑**：传统 DNS（UDP/TCP，端口随便改）、DoH、DoT 任意组合同时启用，谁快用谁。
- **🔧 端口全自定义**：传统 DNS、DoT 的服务器地址和端口（1–65535）随便填；DoH 还能自定义完整 URL（可带端口）。
- **📡 IPv4 / IPv6 分别设置**：传统 DNS 和 DoT 都能分别填 IPv4 和 IPv6；两个都填时优先 IPv4，失败自动切 IPv6。
- **⭐ 自定义预设 + txt 一键导入**：常用服务器存成预设，点一下就切换；还能从一个 txt 文件批量导入几十上百个服务器。
- **🧭 五种分流策略**（不用懂也能用，默认「智能分流」就很好）：
  - 全部走传统 DNS / 全部走 DoH / 全部走 DoT
  - **智能分流（默认）**：按顺序 DoH → DoT → 传统 DNS 尝试，哪条通走哪条
  - **并行竞速**：每条查询同时发往所有通道，取最快的回答
- **🔀 按域名分流**：只有「确定是浏览器网页」的域名（`www.` 开头，或 `bilibili.com` 这类裸注册域名）走加密通道；App 的接口 / 推送 / 统计域名直通底层系统 DNS，保证 App 行为与没装本应用时一致。判定不符合预期时，可在「日志」页直接勾选该域名加入**白名单**（名单内的域名一定走加密通道，并自动覆盖其子域名），也能在配置页手动填写。日志列表支持**关键词搜索**（空格分隔多个词，域名与通道名都能搜），上百条记录里定位某个域名只需敲几个字。
- **🔒 只接管 DNS，不碰你的其他流量**（默认）：只拦截 DNS 查询，网页、视频、游戏的流量照常走原路，不会变成全局代理。
- **📶 接管模式（可选、默认关）**：本机开热点 / USB 网卡 / 以太网共享时，让**下游设备**的 DNS 也进本应用。开启后申请默认路由，本机与下游设备的全部流量都会进隧道——**被抓进来的包必须由本应用转发出去**，所以这个模式下没有流量能"完全绕开"本应用；域名判定决定的是：网页域名走加密 DNS + 本应用链路，App 域名与未识别地址走系统 DNS + 原样直连（不改写解析结果）。不需要 root / Shizuku。只想让本机走加密 DNS 就保持关闭。**开启前请到开发者选项关闭「网络共享硬件加速」**——**华为 / 荣耀默认开启该项**，不关会让下游流量绕过 VPN、DNS 不生效。
- **🏠 完全本地、零追踪**：所有配置存在你手机上，无账号、无服务器、无广告、无统计 SDK。
- **🔄 内置检查更新**：「关于」页一点即可检查新版本。按 IP 判断地区——中国大陆自动走 **Gitee** 下载，其它地区走 **GitHub**，也可手动指定下载源；Android 10+ 用系统下载器后台下载，完成后自动弹出安装界面。
- **🌙 跟随系统深色模式**：手机开启深色主题时，应用界面自动同步切换为深色，无需手动设置。
- **🌘 防休眠防烧屏模式（可选）**：启动服务后自动进入**横屏全屏黑屏**并保持屏幕常亮，长时间挂机既不断流、也不会把静态画面烙在屏上。可二选一：**OLED 模式**（真纯黑 + 亮度压到最低，OLED 像素真正熄灭）或**时钟模式**（白色像素电子钟，可选 `时:分:秒`/`时:分`、24/12 小时制）。黑屏下单击屏幕会显示中英双语退出提示，按返回键退出；配置页也有「立即进入黑屏 / 时钟」按钮，不必等下次启动服务。

---

## 三、快速上手（3 分钟）

1. 下载 [`DNSSwitch-26.12.1-release.apk`](dist/) 安装；首次打开时系统会弹出 **VPN 权限** 请求（仅用于接管 DNS，不会转发你的其他流量）。
2. 在「**配置**」页打开你想用的通道（传统 DNS / DoH / DoT），填服务器地址与端口，或直接点「＋ 存为预设」套用现成服务器。
3. 点「**启动 DNS 服务**」，顶栏出现「运行中」即生效。
4. 切到「**日志**」页可查看最近 100 条查询记录；「**关于**」页可看版本与隐私政策。

> 不会配？应用内置了常见公共 DNS 的预设，点一下就能用。更多预设 / txt 批量导入格式见下方「技术参考」。

---

## 四、工作原理（一句话）

DNSSwitch 在手机里建了一个**虚拟 DNS 服务器**，所有 App 的 DNS 查询都被它接住，再由你配置的「传统 DNS / DoH / DoT」通道并行发出去取回结果——你的查询从此可以走加密通道，也可以和传统 DNS 并肩作战。

---

## 五、感谢使用的开源项目

DNSSwitch 站在开源巨人的肩膀上，特此致谢：

| 项目 | 用途 | 协议 |
| --- | --- | --- |
| [OkHttp](https://github.com/square/okhttp)（Square） | DoH（RFC 8484）等 HTTP 请求 | Apache-2.0 |
| [Kotlin](https://github.com/JetBrains/kotlin)（JetBrains） | 应用开发语言 | Apache-2.0 |
| [Android](https://source.android.com/) / [AndroidX Core KTX](https://developer.android.com/jetpack/androidx)（Google） | 运行平台与核心库 | Apache-2.0 |
| [Android Gradle Plugin](https://developer.android.com/build) + [Gradle](https://gradle.org)（Google） | 构建工具链 | Apache-2.0 |
| [JUnit](https://github.com/junit-team/junit4) | 单元测试框架 | EPL-2.0 |
| [org.json](https://github.com/stleary/JSON-java) | 测试用的 JSON 解析 | MIT / 公有领域 |

---

## 六、开源协议

本项目以 **[MIT-0](LICENSE)（MIT No Attribution）** 协议开源：你可以自由地使用、修改、分发、甚至商用，**无需署名、无需保留版权声明**。

---

</details>

<details>
<summary>🇬🇧 English</summary>

## 1. The pain points of today's Android DNS tools

Almost every DNS-switcher / encrypted-DNS app on Android forces you into an **either/or** choice:

| Type of tool | Can do | Cannot do |
| --- | --- | --- |
| **Supports custom DNS addresses** (e.g. set DNS to `223.5.5.5`, custom port) | Freely use the traditional DNS server you trust | ❌ No DoH / DoT encryption |
| **Supports DoT / DoH encryption** | Encrypt your DNS queries (anti-snooping, anti-poisoning) | ❌ Cannot run "custom traditional DNS + DoH + DoT" all at once, in parallel |

The real-world dilemma:

- Want to use a **traditional DNS** you trust (your ISP's, a public resolver, or one with a custom port)? You basically have to give up DoH / DoT encryption.
- Want **DoH / DoT encryption**? Those apps usually let you pick from only a handful of built-in servers — you can't keep your own traditional DNS, let alone run all three together.

> **DNSSwitch exists to fix exactly this: it lets "Traditional DNS (UDP/TCP, custom ports) + DoH + DoT" all be enabled at once and work in parallel — not an either/or choice.**

---

## 2. Feature guide (for beginners)

### What is DNS, and why should you care?

Every time you open a website or use an app, your phone must translate the "domain name" into a "server IP address" — that lookup is called a **DNS query**. By default it is sent in **plaintext**, so your carrier or anyone on the local network can, in theory, see which sites you visit.

**Encrypted DNS (DoH / DoT)** encrypts that lookup so nobody can see what you're resolving. **DNSSwitch** is a small tool that makes encrypted DNS easy on Android — and its standout feature is that **you can keep traditional DNS running alongside encrypted DNS**.

### What DNSSwitch does

- **🌐 Three channels at once**: Traditional DNS (UDP/TCP, any port), DoH and DoT can be enabled in any combination and work together.
- **🔧 Fully custom ports**: server address and port (1–65535) for Traditional DNS and DoT; DoH accepts a full custom URL (with optional port).
- **📡 Separate IPv4 / IPv6**: Traditional DNS and DoT each accept distinct IPv4 and IPv6; when both are set, IPv4 is tried first and IPv6 is the fallback.
- **⭐ Custom presets + txt bulk import**: save favorite servers as presets and apply with one tap; import dozens or hundreds of servers from a txt file.
- **🧭 Five routing strategies** (zero-config friendly — the default "Smart failover" just works):
  - All traditional / All DoH / All DoT
  - **Smart failover (default)**: tries DoH → DoT → Traditional in order, using whichever answers.
  - **Parallel race**: sends every query to all enabled channels at once and takes the fastest answer.
- **🔀 Per-domain routing**: only domains that are clearly browser pages (`www.` prefix, or a bare registrable domain like `bilibili.com`) go through the encrypted channels; app API / push / telemetry domains are passed straight to the underlying system DNS, so apps behave exactly as before. When the guess is wrong, tick the domain in the **Logs** tab to add it to the **whitelist** (whitelisted domains always use the encrypted channels, subdomains included); you can also type entries on the Config tab. The log list has **keyword search** (space-separated terms, matching both domain and channel), so finding one domain among a hundred entries takes a few keystrokes.
- **🔒 DNS-only, no traffic hijack** (default): only DNS queries are intercepted; web, video and game traffic flows as usual — no global proxy.
- **📶 Takeover mode (opt-in, off by default)**: when the phone shares its connection (hotspot / USB Ethernet / Ethernet tethering), **downstream devices**' DNS also goes through the app. It requests a default route, so all traffic from both the phone and downstream devices enters the tunnel — **anything captured must be sent back out by the app**, so no traffic can fully bypass it in this mode. Domain classification decides only this: web domains go through encrypted DNS + the app's path, while app domains and unknown addresses use system DNS and are forwarded as-is (their resolution is not rewritten). No root, no Shizuku. Keep it off if you only want the phone itself on encrypted DNS. **Before enabling, turn off "Tethering hardware acceleration" in Developer options** — Huawei / Honor ship it enabled by default, and it makes tethered traffic bypass the VPN, so DNS never reaches the app.
- **🏠 100% local, zero tracking**: configs live on your device; no accounts, no servers, no ads, no analytics SDK.
- **🔄 Built-in update checker**: one tap on the About tab. The region is detected by IP — mainland China downloads from **Gitee**, everywhere else from **GitHub** — or you can pin the source manually. On Android 10+ the system downloader fetches it in the background and the install screen opens automatically.
- **🌙 Follows system dark mode**: switch your phone to the dark theme and the app follows suit — nothing to configure.
- **🌘 Anti-sleep / anti-burn-in mode (opt-in)**: starting the service also opens a **landscape full-screen black screen** and keeps the display awake — long sessions stay connected without baking a static image into the panel. Two exclusive styles: **OLED mode** (true black, brightness at minimum, pixels genuinely off) or **clock mode** (white pixel-art digital clock, `hh:mm:ss` or `hh:mm`, 24 h or 12 h). Tap the black screen to see the bilingual exit hint; press Back to leave. There is also an **Enter now** button on the Config tab, so you don't have to restart the service.

---

## 3. Quick start (3 minutes)

1. Install [`DNSSwitch-26.12.1-release.apk`](dist/); on first launch the system asks for **VPN permission** (used only to take over DNS — no other traffic is forwarded).
2. On the **Config** tab, enable the channels you want (Traditional DNS / DoH / DoT), fill in server & port, or tap "＋ Save as preset" to apply a ready-made server.
3. Tap **Start DNS Service** — "Running" in the app bar means it's active.
4. The **Logs** tab shows the last 100 queries; **About** shows version and the privacy policy.

> Not sure what to enter? The app ships with presets for common public resolvers — one tap and you're done. See "Technical Reference" below for the txt bulk-import format.

---

## 4. How it works (in one sentence)

DNSSwitch creates a **virtual DNS server** on your phone: every app's DNS query is caught, then resolved in parallel through the Traditional DNS / DoH / DoT channels you configured — so your lookups can travel over encrypted channels while still standing shoulder-to-shoulder with traditional DNS.

---

## 5. Open-source projects we use

DNSSwitch stands on the shoulders of open source — with thanks to:

| Project | Used for | License |
| --- | --- | --- |
| [OkHttp](https://github.com/square/okhttp) (Square) | DoH (RFC 8484) and other HTTP requests | Apache-2.0 |
| [Kotlin](https://github.com/JetBrains/kotlin) (JetBrains) | The app's language | Apache-2.0 |
| [Android](https://source.android.com/) / [AndroidX Core KTX](https://developer.android.com/jetpack/androidx) (Google) | Runtime platform & core library | Apache-2.0 |
| [Android Gradle Plugin](https://developer.android.com/build) + [Gradle](https://gradle.org) (Google) | Build toolchain | Apache-2.0 |
| [JUnit](https://github.com/junit-team/junit4) | Unit-test framework | EPL-2.0 |
| [org.json](https://github.com/stleary/JSON-java) | JSON parsing in tests | MIT / public domain |

---

## 6. License

This project is open source under **[MIT-0](LICENSE) (MIT No Attribution)** — free to use, modify, redistribute and even commercialize, **with no attribution required**.

---

</details>

---

# 技术参考 / Technical Reference

> 以下为开发者向内容（语言无关）。中英双语的「痛点 / 功能简介 / 快速上手 / 致谢 / 协议」见上方切换按钮。

## 架构概览

```
┌─────────────────────────────────────────────┐
│ UI 层：assets/www/index.html + app.js        │
│ （WebView 加载，NativeBridge 桥接）            │
├─────────────────────────────────────────────┤
│ 原生层（Kotlin）                              │
│  DnsVpnService   TUN 接管 / 报文读写循环       │
│  PacketParser    IPv4 / UDP / TCP 报文解析     │
│  ResponseBuilder 响应构造（IP 分片 / TCP RST）  │
│  DnsResolver     分流策略（故障转移 / 竞速）     │
│  Channel 实现     Traditional / Doh / Dot      │
│  ConfigManager   SharedPreferences 持久化      │
└─────────────────────────────────────────────┘
```

- **传统 DNS**：UDP 优先，TC 位置位自动转 TCP 重试；每次查询独立 socket 并 `protect()` 防环路
- **DoH**：OkHttp 发起 `POST application/dns-message`（RFC 8484），失败回退 GET `?dns=base64url`
- **DoT**：SSLSocket + 2 字节长度前缀 framing（RFC 7858）。填**主机名**时设置 SNI 并做证书主机名校验；填 IP 时跳过主机名校验
- **bootstrap 解析**：VPN 启动后系统 DNS 已被自身接管，若再用系统解析器解析 DoH / DoT 的主机名会形成自查询死循环。主机名改由 `Bootstrapper` 用 protected socket 向传统 DNS 直发原生 A / AAAA 查询获得
- **IP 分片**：响应超过 MTU 1500 时按 8 字节倍数分片回传；TCP DNS 查询直接回 RST 让 App 快速回退 UDP

## 预设与 txt 导入

在任一通道卡片点「**＋ 存为预设**」可把当前填写的服务器存成预设，之后以快捷标签形式出现在卡片下方，点击一键切换。「**管理预设**」可查看全部、应用、删除，以及批量导入。

导入的 txt **每行一条**，格式：`地址 空格 名字 空格 分类`

- 分类写在**行末**，取值 `dns` / `doh` / `dot`，**不区分大小写**
- 名字是中间 token，可带空格（`1.1.1.1 Cloudflare 家庭版 DNS`）
- 省略分类时按地址形态推断：`http(s)://` → DoH，IP → 传统 DNS，其他主机名 → DoT
- **同分类 + 同名字的条目自动合并**，IPv4 与 IPv6 两行合成一条预设
- 以 `#` 或 `//` 开头的行、空行忽略；地址不合法的行被跳过并提示

示例：

```
223.6.6.6 阿里云 DNS
2400:3200::1 阿里云 DNS
dns.alidns.com 阿里云 DoT
https://dns.alidns.com/dns-query 阿里云 DoH
119.29.29.29 腾讯 DNS
https://doh.pub/dns-query 腾讯 DoH
```

上面 6 行生成 4 条预设，其中「阿里云 DNS」同时带 IPv4 与 IPv6。

## 检查更新

「关于」页的「检查」按钮读取最新版 Release 并与当前版本比较：

- **数据源**：GitHub `api.github.com/repos/georgechou0517/DNSSwitch/releases/latest` 与 Gitee `gitee.com/api/v5/repos/georgechou17/DNSSwitch/releases/latest`
- **下载源**：默认 `auto`——按 IP 归属判断，中国大陆走 **Gitee**、其它地区走 **GitHub**；「关于」页可手动固定为 Gitee / GitHub（持久化保存）
- **地区判断**：优先查 IP 归属接口（3 秒超时），失败后回退到「系统语言 + 时区」猜测，结果缓存 7 天，不会每次检查都多一个请求
- **版本比较**：`26.12.1`（年.月.本月更新次数）按数值逐段比较——不会把 `26.10.10` 误判为小于 `26.10.2`；tag 的 `v` 前缀、debug 包的 `-debug` 后缀都会忽略
- **APK 挑选**：Release 资产里优先选名字不含 `debug` 的 APK
- **下载与安装**：Android 10+ 交给系统 DownloadManager 下载到应用私有目录（**无需存储权限**），完成后自动调起系统安装界面；Android 9 及以下回退为用浏览器打开下载链接
- **尚未发布 Release 时**：接口返回 404，界面提示「未能获取最新版本信息」，属预期行为

> 检查更新只请求公开的 Release 元数据，不上传任何设备信息，也不含任何统计 SDK。

## 项目结构

```
app/src/main/
├── java/com/dnsswitch/
│   ├── MainActivity.kt          WebView 宿主 / VPN 授权 / 文件选择器
│   ├── web/WebAppInterface.kt   JS ↔ 原生桥接
│   ├── config/                  配置模型 + 预设模型 + SharedPreferences 持久化
│   ├── dns/                     DNS 报文工具 / 三通道 / bootstrap / 分流 / 统计
│   ├── update/                  检查更新：版本比较 / 双源查询 / 下载安装
│   └── vpn/                     VpnService / 报文解析与响应构造
│       └── forward/             接管模式：用户态 UDP/TCP 直连转发（PacketCodec / UdpRelay / TcpRelay）
├── assets/www/                  index.html / app.css / app.js / privacy.html
└── res/                         图标 / 主题 / 字符串
```

## 路线图

- [x] P0：VpnService 接管、传统 DNS 自定义、DoH、DoT、三者同开、列表式 UI、配置持久化
- [x] P1：状态展示、日志（最近 100 条）、通道连通性测试、按钮动效、检查更新、深色模式
- [ ] P2：域名分流、开机自启、DNS 缓存、多配置切换
- [x] 按域名分流：网页域名走加密通道，App 域名直通系统 DNS
- [x] 接管模式（热点 / 共享，可选、默认关）：默认路由 + 用户态直连转发，按「域名 → IP」映射判定网页 / App 流量，免 root、免 Shizuku
- [ ] P3：接管模式的 IPv6（`::/0` + IPv6 转发）、按域名做真实的分流出口
- [ ] P3：上游按延迟自动择优、按设备分流
- [x] 防休眠防烧屏模式：启动服务后进入横屏全屏黑屏并保持常亮；OLED 模式（真纯黑）与时钟模式（像素电子钟）二选一

## 常见问题

- **点「启动」提示启动失败**：具体原因会显示在运行控制卡片下方并记入「日志」页。常见原因：设备上已有其他 VPN 在运行、VPN 授权被撤销、厂商安全中心拦截 VPN 权限。关闭其他 VPN 后重试。
- **启动成功但解析没变化**：确认至少启用一条通道且服务器/端口正确；用运行状态卡片里的「测试」按钮验证单通道连通性。部分 ROM 需把本应用加入电池优化白名单。
- **日志里为什么有「系统 DNS」的条目？**：这类域名被判定为「非网页」（如 `api.douyin.com`、`hm.baidu.com`），按设计直通底层网络的 DNS，不走加密通道——目的是不改变 App 原本的解析结果。判定规则保守：`www.` 开头，或「裸注册域名 + 常见门户后缀」；带其它子域名的一律按 App 域名处理。所以像 `m.bilibili.com` 这类移动站也会被漏判（走系统 DNS，只是没加密，功能不受影响）——在「日志」页勾选它即可强制走加密通道。
- **服务运行一段时间后被系统杀掉**：加入电池优化白名单，并在最近任务里锁定后台。
- **可以让共享给下游设备（USB 网卡 / 路由器 / 热点）的流量也走我设的 DNS 吗？**：两条路。① **默认（不开接管模式）**：本应用只接管本机 DNS，不代理任何流量；下游设备若经系统的「共享 DNS 转发器 + 系统解析器」查询，其 DNS 会自然落到本应用的三通道上，否则用系统 DNS——这取决于 ROM，本应用不介入。② **开启接管模式**：申请默认路由，把本机与下游设备的全部流量收进隧道，DNS 由三通道接管、其余由内置转发器直连送出；因为 TUN 只能全抓或全不抓，这个模式下没有流量能完全绕开本应用，耗电与延迟略增，个别依赖 HTTPDNS / 内网地址的 App 可能受影响。**用接管模式前务必到开发者选项关闭「网络共享硬件加速」（华为 / 荣耀默认开启）**，否则下游流量会绕过 VPN。

## 从源码构建

环境要求：JDK 17、Android SDK（Platform 34、Build-Tools 34.0.0）。

```bash
git clone https://github.com/georgechou0517/DNSSwitch.git
cd DNSSwitch
echo "sdk.dir=/path/to/Android/sdk" > local.properties
./gradlew assembleDebug    # → app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease  # 需先生成签名密钥
```