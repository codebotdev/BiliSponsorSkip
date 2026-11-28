# App 广告拦截（fork 扩展）

此扩展以 BiliSponsorSkip 上游 `43c154330a457a0cc4040ad7069a762878fb24ae`
（v1.3.6 发布后的 master）为基线，将六组 App 内广告处理集中到一个可选功能。
播放器的空降、片段查询、投稿、投票和统计逻辑无需调整。

## 开启与关闭

1. 在 LSPosed 中启用此模块，并勾选你使用的 B 站客户端。
2. 打开独立“哔哩空降助手”设置，或 B 站内的空降助手设置。
3. 保持“启用模块功能”开启，并打开“拦截 App 广告”。内嵌设置需点击“保存”。
4. 首次开启后强制停止 B 站再打开，让开屏和其他页面从头创建。

新功能默认关闭。两种设置入口使用上游已有的设置广播与宿主镜像同步，重启后保留状态。
每次拦截读取当前两个开关；任一开关关闭，后续广告处理走宿主原逻辑。
已经隐藏的 View、已经清空的响应不能通过切换开关还原，需重新打开页面或重启 B 站。
仅对本模块已经创建的空占位 ViewEntry 保留绑定保护，避免切换开关时发生宿主类型转换错误。

## 拦截范围与目标

| 组别 | 入口 | 处理方式 |
| --- | --- | --- |
| 缓存开屏商业页 | `SplashManager` 的静态 `(SplashOrder) → BaseSplash` 工厂；HD `page.x.a(Splash)`；HD `MainSplashHelper(Splash, boolean) → Fragment` | 开启时让商业页面工厂返回 null；不额外拦截开屏 HTTP 请求 |
| 播放页/暂停页 | `ViewBindings.findChildViewById` 的 `underplayer_container`；`AdPausedPagePanel.onCreateView`；`VDPausedPage.getCountDownView`；`DetailAdService.showPanel` | 隐藏下方广告容器，替换暂停广告视图并请求关闭，跳过广告面板 |
| 首页广告标识 | 同时满足 Pegasus 接口与三个广告字段类型的模型，返回 String 的方法 | 将含 `ad_av` 或等于 `cm`/`cm_v2` 的单独标识改成 `unknown`；保留 `cm_v2:3` 等带冒号值 |
| 视频提及推广 | 按字符串定位组件的 `createViewEntry(Context, ViewGroup)` 和对应 `bindToView` | 返回包裹 `Space` 的宿主 ViewEntry；只跳过本模块占位对象的绑定 |
| 会员/活动素材 | 按字符串定位 Retrofit 的 `onResponse(Call, Response)` | 仅清空下列物料成功包装中的实例引用字段，保留原回调完成流程 |
| 免流引导 | 按类/方法字符串定位 network service 的 suspend 方法；HD 固定 service 的 `(String, boolean, Continuation)` | 返回宿主 `kotlin.Unit`，跳过免流 Toast |

活动物料仅匹配 `api.bilibili.com`、`app.bilibili.com` 上三条精确路径；查询参数不会扩大匹配范围：

```text
/pgc/activity/deliver/material/receive
/x/vip/gsm/activity/preload
/pgc/season/player/ogv/cards
```

播放页与 Pegasus 只在非 HD、非 Play 版尝试；视频提及与活动物料在非 HD 尝试。
沿用上游粉版、概念版、Play 版、HD 版作用域；并不意味着这四种宿主已全部实机验证。
未加入动态流、直播、搜索、底栏精简、短视频广告过滤、模型评分或其他 FuckBiliAds 功能。

## 兼容性与诊断

- 使用上游已有的 Xposed API 82、DexKit 2.2.0，不新增依赖。
- 固定入口在 `Application.onCreate` 前安装，动态目标沿用上游后台 DexKit 初始化线程，避免并行扫描占用大量内存。
- 动态解析不使用未经验证的短混淆类名。反射签名不匹配或结果不唯一时跳过该组，保留宿主行为。
- 每组独立容错。解析缓存位于宿主 cache 目录，按 base APK 路径、更新时间、大小及解析规则版本失效，并重新验证缓存中的签名。
- 当前沿用上游 `sourceDir`，扫描 base APK；只出现在 split APK 的目标可能无法解析。
- 诊断沿用 `BiliSponsorSkip.log`：查找 `adblock installed`、`ad resolver`、`adblock first hit`。
- 安装成功只说明方法被挂接；出现 `first hit` 才表示在该进程实际触发过对应拦截。
- 不把完整请求 URL、query 或响应体写入新增诊断日志。

这份扩展的 JVM 回归测试覆盖广告标识边界、精确 URL 匹配、物料字段清理和占位对象身份判断。
宿主类兼容性与页面效果需要在实际 B 站 APK + LSPosed 环境检查，单元测试不能替代真机测试。

建议设备检查：关闭新开关时原空降功能正常；开启后逐项检查开屏、暂停、视频详情、首页、视频提及和免流提示；
关闭并重开页面后恢复宿主处理；分别从独立和内嵌设置修改并重启确认同步；检查正常视频播放、会员状态和其他 API 未受影响。

## 维护与构建

运行时代码集中在 `app/src/main/java/com/retrsoft/bilisponsorskip/adblock/`。
现有文件只增加 `XposedInit.kt` 的两处调用，以及四个设置文件的开关读写/UI。
避免改上游播放器与 CI/构建配置，方便 `git merge upstream/master` 或将该功能提交 cherry-pick 到新基线。
更改动态定位规则时递增 `AdHookResolver.CACHE_SCHEMA`，防止继续使用旧解析结果。

需要 JDK 17、Android SDK 35 与 Build Tools 35.0.0。调试验证：

```sh
./gradlew --no-daemon testDebugUnitTest assembleDebug
```

构建自己的已签名 release 包，利用上游现有 Gradle 属性，无需更改构建脚本：

```sh
export ORG_GRADLE_PROJECT_releaseVersionName=1.3.6-adblock.1
export ORG_GRADLE_PROJECT_releaseVersionCode=1003007
export ORG_GRADLE_PROJECT_releaseStoreFile=/absolute/private/path/fork-release.jks
export ORG_GRADLE_PROJECT_releaseStorePassword='your-local-password'
export ORG_GRADLE_PROJECT_releaseKeyAlias=bilisponsorskip-fork
export ORG_GRADLE_PROJECT_releaseKeyPassword='your-local-password'
./gradlew --no-daemon testReleaseUnitTest assembleRelease
```

`releaseVersionName/Code` 必须显式传入，因为上游开发分支的 fallback 版本仍为 `0.2.4`/`6`。
签名私钥、密码、local.properties、APK 与构建缓存不进入 Git 或源码 ZIP。
此 fork 与官方版本使用不同签名，不能直接覆盖官方同包名安装；升级此 fork 时需继续使用同一 fork 签名。

## 行为研究来源

参考 [FuckBiliAds v1.4.1](https://github.com/feSHt377/FuckBiliAds/tree/v1.4.1)
公开代码中可观察的宿主入口、签名、接口路径与功能行为，使用空降助手的 Kotlin/Xposed API 独立实现。
未复制其源文件、Hook 框架、设置系统或 DexKitHelper 实现。
本扩展随 BiliSponsorSkip 源码使用仓库已有 GPL-3.0 许可。

定位参考：

- [MainHook](https://github.com/feSHt377/FuckBiliAds/blob/v1.4.1/app/src/main/java/com/fuck/bili/ads/MainHook.java)
- [BiliSplashSniper](https://github.com/feSHt377/FuckBiliAds/blob/v1.4.1/app/src/main/java/com/fuck/bili/ads/BiliSplashSniper.java)
- [BiliGsonLobotomy](https://github.com/feSHt377/FuckBiliAds/blob/v1.4.1/app/src/main/java/com/fuck/bili/ads/BiliGsonLobotomy.java)
- [BiliMentionedSniper](https://github.com/feSHt377/FuckBiliAds/blob/v1.4.1/app/src/main/java/com/fuck/bili/ads/BiliMentionedSniper.java)
- [VIPPredict](https://github.com/feSHt377/FuckBiliAds/blob/v1.4.1/app/src/main/java/com/fuck/bili/ads/VIPPredict.java)
- [FreeDataToastSniper](https://github.com/feSHt377/FuckBiliAds/blob/v1.4.1/app/src/main/java/com/fuck/bili/ads/FreeDataToastSniper.java)
