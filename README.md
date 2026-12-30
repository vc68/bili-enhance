# 哔哩哔哩增强（LSPosed 模块）

面向 **哔哩哔哩 Android 7.4.0（versionCode 7040300）** 的 LSPosed 模块，解决两个问题：

1. **拦截 PCDN** —— 强制视频走官方 CDN，避免被调度到慢速 PCDN 节点
2. **延长预缓冲** —— 突破播放器原生 60 秒缓冲上限

> ⚠️ 仅适配 7.4.0。B 站升级后混淆类名会变，需按文末「版本适配」重新定位。

---

## 目录结构

```
bili-enhance/
├── app/
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml          # xposed 三条 meta-data
│       ├── assets/xposed_init           # 入口类全名
│       └── java/com/local/biliprobe/
│           └── BiliEntry.java           # 全部逻辑（单文件）
├── .github/workflows/build.yml          # push 自动出 APK
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
└── gradlew / gradlew.bat / gradle/wrapper/
```

依赖：AGP 8.5.2 + Gradle 8.7 + JDK 17 + `de.robv.android.xposed:api:82`（compileOnly）

---

## 编译

```bash
# 方式一：本地
./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk

# 方式二：推送到 GitHub，Actions 自动构建并在 Artifacts 中提供 APK
```

`local.properties` 需自行创建（已被 gitignore）：

```
sdk.dir=/path/to/Android/Sdk
```

> release 变体使用仓库自带 `keystore/debug.keystore` 签名（alias `androiddebugkey`，密码 `android`），本地与 GitHub Actions 打出来的包签名一致（证书 SHA-256 `43805eab87e002fd16baa70eb1389459e80ed04fd40e29d8934e886faa4090b4`），可直接覆盖安装。
> **勿重新生成 keystore、勿改包名 `com.local.biliprobe`**，否则已安装用户只能卸载重装。

---

## 安装

1. 安装 APK
2. LSPosed 管理器 → 模块 → 启用「哔哩哔哩增强」
3. 作用域勾选「哔哩哔哩」
4. 强制停止 B 站后重新打开

前提：设备已 root 且安装 LSPosed（Zygisk 模式）。

---

## 运行时调试

所有参数可通过系统属性调整，**改完必须 force-stop B 站才生效**。

```bash
# 关闭 PCDN 拦截（默认开启）
adb shell su -c 'setprop debug.bili.pcdn 0'

# 自定义水位数组（毫秒，原生只解析 7 个槽位）
adb shell su -c 'setprop debug.bili.watermarks 3000,5000,7000,10000,15000,45000,600000'

# 自定义缓存时长上限（毫秒，默认 1800000）
adb shell su -c 'setprop debug.bili.maxcache 1800000'

# 自定义最大缓冲字节（默认 512MB，但原生会钳制到约 153MB）
adb shell su -c 'setprop debug.bili.maxbytes 536870912'

# 开启缓冲采样日志（默认关闭）
adb shell su -c 'setprop debug.bili.log 1'

# 恢复默认：清空属性
adb shell su -c 'setprop debug.bili.pcdn ""'

# 生效
adb shell su -c 'am force-stop tv.danmaku.bili'
```

日志标签 `[BiliEnhance]`，查看：

```bash
adb logcat | grep BiliEnhance
```

开启 `debug.bili.log 1` 后会每 5 秒输出：

```
cached=45002ms bytes=13312605
```

第一个值是已缓冲时长，第二个是已缓冲字节。**这是验证缓冲是否生效的唯一硬指标。**

---

## 技术原理（重要，改代码前必读）

### 一、PCDN 拦截

**关键认知：B 站不是改 URL，而是在原生层把连接替换到 PCDN 节点。**

实测抓包特征：

```
TCP 连接目标：39.184.180.135:8000（中国移动）
HTTP Host 头：upos-sz-mirrorcos.bilivideo.com（官方）
```

所以任何基于 URL、域名、DNS 的方案（包括路由器的域名屏蔽）都拦不住。`playurl` 的 `ResponseUrl.getUrl()` 拿到的永远是官方地址。

正确做法是关闭 `libijkplayer.so` 里注册的原生选项：

```java
setOpt(player, IJK_OPT_CATEGORY_PLAYER, "p2p_only_pcdn_enable", "0");
setOpt(player, IJK_OPT_CATEGORY_PLAYER, "p2p_only_pcdn_by_url", "0");
setOpt(player, IJK_OPT_CATEGORY_PLAYER, "p2p_mcdn_replace_enable", "0");
```

这些选项名可在 `lib/arm64-v8a/libijkplayer.so` 的字符串池中搜到，附近还有日志串
`use pcdn, origin url %s` 可佐证。

**实测效果**：同一视频，拦截前 0.38 MB/s（走移动 PCDN），拦截后 2.83~5.83 MB/s（走官方 CDN）。

### 二、延长预缓冲

**60 秒上限的真正来源**是 `tv.danmaku.videoplayer.core.media.ijk.d#y()` 返回的硬编码字符串：

```
"3000,5000,7000,10000,15000,45000,60000"
```

单位毫秒，末位 60000 即 60 秒。

反编译该方法可见：

```
const-string v0, "ijkplayer.buffer_config"
const-string v1, "3000,5000,7000,10000,15000,45000,60000"
invoke-static {v0, v1}, d.l(String, String) -> String
return-object v0
```

**坑点：原生只解析 7 个槽位。** 往后追加（写成 10 个元素）会被丢弃，必须**替换第 7 位**：

```java
// 正确
"3000,5000,7000,10000,15000,45000,600000"
// 错误（多余的会被忽略，等同没改）
"3000,5000,7000,10000,15000,45000,60000,120000,300000,600000"
```

### 三、走过但无效的路（避免重复踩坑）

以下参数实测**对 60 秒上限无效**，不要浪费时间：

- `next-high-water-mark-ms` / `last-high-water-mark-ms` / `first-high-water-mark-ms`
- `auto-water-mark`（设为 0 反而让缓冲崩溃到 1~2 秒）
- `buffering-water-mark-string`（是数组字符串，塞单个数值会解析异常）
- `play-buffer-water-mark`
- hook `playurl.v1.ResponseUrl#getUrl()` 改 URL（PCDN 不走 URL 层）

另外：**B 站自身从不调用 `IjkMediaPlayer#setOption`**，所以选项必须由模块在构造函数里主动注入。

---

## 已知限制

1. **缓冲上限被原生钳制在约 153MB**。设 `max-buffer-size=512MB` 无效，原生层硬编码。
   - 实测 1080P 普通码率：60 秒 → 93 秒
   - 高码率片源（如 18Mbps）：受字节上限压缩，只有约 2 分钟
2. **高码率视频仍会卡**。单条 CDN 连接上限约 2 MB/s（16 Mbps），超过此码率的片源缓冲会被吃干。
3. **多线程预取未实现**。播放器数据通路在 native 层，LSPosed 无法干预。理论可行方案是实现
   `IMediaDataSource` 自建并行下载，工程量较大。
4. 日志中的 `queue_bak avpackets is full 350` 是 B 站播放器自身行为，原生配置下同样出现，与模块无关。

---

## 版本适配（B 站升级后如何修）

1. 从设备拉取新 APK：
   ```bash
   adb shell pm path tv.danmaku.bili
   adb pull /data/app/.../base.apk
   ```
2. 解压出 `classes*.dex`，用 Android SDK build-tools 的 `dexdump` 反汇编：
   ```bash
   dexdump -d classes10.dex | grep -B50 "ijkplayer.buffer_config"
   ```
   找到引用该字符串的类与方法（7.4.0 是 `tv.danmaku.videoplayer.core.media.ijk.d#y`），
   确认返回的默认数组，替换 `BiliEntry.hookPlayUrl` 中的类名。
3. PCDN 选项名一般不会变，可先用以下命令确认仍存在：
   ```bash
   python -c "import zipfile;b=zipfile.ZipFile('base.apk').read('lib/arm64-v8a/libijkplayer.so');print(b.find(b'p2p_mcdn_replace_enable'))"
   ```
4. 改完编译安装，用 `debug.bili.log 1` 观察 `cached=` 是否突破 60000ms 验证。

---

## 免责声明

仅供个人学习与自用。修改客户端行为可能违反服务条款，使用风险自负。
