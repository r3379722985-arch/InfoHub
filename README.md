# InfoHub

拾讯。Android 上的信息聚合和离线剪藏应用。

版本：v2.0.4（`versionCode = 8`）。包名 `com.infohub.app`。最低 Android 8.0（API 26）。

## 功能

- 订阅 RSS，以及没有 RSS 的列表页。自定义规则支持 `JSON_LIST` 和 `HTML_LIST`。
- 用系统 JobScheduler 定时巡检，可选关闭、1 小时、3 小时、6 小时。不常驻后台进程。
- 本地对多来源的相近内容去重，生成今日简报，可复制或通过 Webhook 推出。
- 收藏网页正文。正文提取失败时，可回退到 `r.jina.ai`。阅读页支持划线。
- 桌面小组件显示今日条目，并可手动刷新、快速收入剪藏。
- 可选的 AI 总结和打标签，默认关闭。接口兼容 OpenAI 格式。Key 用 Android Keystore 加密保存在本机。不填 Key 时，其余功能仍可离线使用已保存的内容。

## 安装

安装 Release 里的 `InfoHub_v2.0.4_release_testkey.apk`。

这个 APK 使用测试签名。如果手机上已装过同一测试签名的旧版本，可以直接覆盖。如果旧版本签名不同，需要先卸载再安装，卸载会清掉本地数据。

## 构建

需要 JDK 17、Android SDK 34、Gradle 8.7。仓库没有附带 `gradlew`，请使用本机 Gradle。

```bash
gradle runPureUnitTests
gradle clean runPureUnitTests assembleRelease lintRelease
```

## 注意

- 权限只有网络、网络状态、开机后恢复定时任务、通知。
- 禁止明文 HTTP，备份关闭。
- 抓取外部链接时会拦截内网、本机和云主机元数据地址。使用代理 Fake-IP（如 198.18.0.0/15）时，公网域名解析到该网段会被放行。
- AI 总结会把正文发到你自己填写的接口，不用这个功能就不要填 Key。

## 协议

MIT License。见 [LICENSE](LICENSE)。
