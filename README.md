# screen-translate-android

安卓端识屏翻译（英→中）。MediaProjection 抓屏 + ML Kit 离线 OCR/翻译 + 悬浮层原位覆盖。

- 独立仓库，独立版本号，独立 CI。**不引用任何其它端的代码**，只读 `screen-translate-spec` 的数据。
- 最低 Android 8.0（API 26），targetSdk 34，arm64。
- 只做英→中。中→英不做（不是给外国人用的）。

## 装

1. 传 `screentranslate-*.apk` 到手机，文件管理器里点安装（允许"未知来源"）。
2. 打开 App → 授权悬浮窗 → 授权通知 → 点"开始识屏" → 系统录屏确认框选"整个屏幕" → 开始。
3. 悬浮球上点开菜单：暂停/继续、术语表、翻译来源、单句自检。

## 功能

| 项 | 说明 |
| --- | --- |
| 识屏 | 每 320ms 抓一帧，OCR 出文本块，只翻最大的 24 块 |
| 覆盖 | 半透明全屏层，按 OCR 框逐块画译文，字号自适应 |
| 术语 | 内置 135 条（137 行，含重复覆盖项），支持 `原文 => 译法 | 错译1, 错译2 @@ 语境正则`；长按悬浮球可添加 |
| 引擎 | 默认 ML Kit 离线（英→中模型一次性下载）；可切到自建/LibreTranslate 服务 |
| 回落 | 服务挂了自动静默回落到离线模型，不打断识屏 |
| 热键 | 安卓无全局组合键，走悬浮球（不受系统限制） |

## 安全

见 [SECURITY.md](SECURITY.md)。要点：

- `allowBackup=false` + `dataExtractionRules` 全排除：adb/云备份拿不走术语表与审计日志。
- 抓屏服务 `exported=false`，第三方 App 无法拉起。
- 出网策略：https 任意；**http 只放行回环/私网**；公网明文一律拒（`UrlPolicy`，有单测）。
- 服务调用带 `X-Auth-Token`，响应 64KB 上限，请求单条 2000 字符上限，不跟随重定向。
- 术语表读写有硬上限（512KB / 4000 行 / 单条 120 字符），恶意词表撑不爆内存。
- 审计日志只记元数据（时间/事件/主机/字节/耗时/错误码），不记原文译文；256KB 滚动。

## 开发

```bash
# 1) 拉契约仓库（只取数据）
git clone https://github.com/<owner>/screen-translate-spec ../screen-translate-spec
# 2) 同步术语表（会校验 sha256）
SPEC_DIR=../screen-translate-spec node tools/sync-spec.mjs
# 3) 体检（CI 同款）
SPEC_DIR=../screen-translate-spec node tools/check-boundaries.mjs
# 4) 单测 + 打包
gradle :app:testDebugUnitTest :app:assembleDebug
```

工具链：JDK 17 + Gradle 8.7 + Android SDK 34（CI 用 gradle/actions/setup-gradle 锁 8.7）。`local.properties` 里写 `sdk.dir=...`。

## 已验证 / 未验证

- 已验证：编译通过；单测（术语向量 12 条 + 地址策略 4 组）全绿；`apksigner verify` 通过（debug 签名）。
- 未验证：真机帧率、OCR 耗时、覆盖层对齐、Android 14 投屏确认后续跑、长时间温升。构建机无 KVM，跑不了模拟器。
- 闪退了请给：`adb logcat -s AndroidRuntime`。

## 许可证

MIT
