# 安全说明 · screen-translate-android

本仓库按 `KBX 审计包`（2026-12-20，5 个公开仓库逐文件审计 + 动态验证）总结出的**通用问题模式**逐条自查并整改。
下表每一行都能在代码里指到位置，`tools/check-boundaries.mjs` 把可自动判定的项写进了 CI。

## 已修

| # | 审计里的问题模式 | 本仓库原来的状态 | 现在 |
| --- | --- | --- | --- |
| 1 | `allowBackup=true` 让 adb/云备份把私有数据带走（linux-box / course-timetable 均有） | `allowBackup="true"` | `allowBackup="false"` + `res/xml/data_extraction_rules.xml` 对 `root/file/database/sharedpref` 全排除，云备份与设备迁移都拿不走 |
| 2 | `exported` 组件暴露（审计里 receiver/service 被外部拉起） | 抓屏服务本就 `exported="false"` | 保持不变，并在 CI 里断言：service 一旦变 `exported=true` 直接失败 |
| 3 | 明文出网 / 无 token 的本地服务（remote-cmd 明文端口、neiwang relay 裸 TCP 同类） | 任意 `http://` 都能存，无鉴权 | `UrlPolicy`：https 任意；**http 仅回环/私网/`.local`**；公网明文直接拒。请求带 `X-Auth-Token`；公网地址未填 token 不许保存 |
| 4 | 兜底下载不校验完整性（linux-box 只查 gzip 魔数） | 无下载逻辑 | 术语表按 `MANIFEST.json` 的 sha256 校验（`tools/sync-spec.mjs`，CI 必跑） |
| 5 | 反序列化 RCE（kcb-ocr `np.load(allow_pickle=True)`） | 无 | Java 侧不引入任何 `ObjectInputStream`/`pickle`；CI 禁用 `pickle`、`ProcessBuilder`、`Runtime.exec` |
| 6 | 输入不限量导致内存/解析崩溃 | 术语文件与响应体无上限 | 术语表 512KB / 4000 行 / 单条 120 字符；服务响应 64KB；请求单条 2000 字符；不跟随重定向（`instanceFollowRedirects=false`） |
| 7 | 失败即崩，没有降级路径 | 服务异常时直接返回原文，并把它写进缓存 | 静默回落 ML Kit 离线模型；失败结果不进缓存，下次自动重试；审计里记 `engine_fail` + `engine_downgrade` |
| 8 | 没有可追溯的操作记录（neiwang 的 audit.jsonl 是正例） | 无 | `Audit.kt` 写 `filesDir/audit.jsonl`，格式对齐 `screen-translate-spec/schema/audit.schema.json`，只记元数据，256KB 滚动 |
| 9 | 仓库结构：跨端共享运行时 / monorepo | 一个仓库里塞 Android + 空的 windows + 词表 | 拆成 `screen-translate-spec`（只有数据与文档）+ 本仓库（只有 Android）。术语表靠 sha256 校验同步，逻辑各端自实现 |
| 10 | 依赖不锁版本（kcb-ocr requirements 不锁） | 依赖写死具体版本但无校验 | 依赖全部固定版本号；CI 用 gradle/actions/setup-gradle 锁死 Gradle 8.7，不跟系统版本漂移 |

## 已知且接受的取舍

| 项 | 为什么留着 | 风险 |
| --- | --- | --- |
| `android:usesCleartextTraffic="true"` | 局域网自建服务（192.168.x.x:5000）天然是 http；Android 的 `network_security_config` 只能按域名白名单，无法按私网段放行 | 由应用层 `UrlPolicy` 兜住：公网明文一律拒。系统层仍允许明文，属于已知残余风险 |
| `INTERNET` 权限 | ML Kit 首次下载英中模型；可选服务引擎 | 应用不做任何后台主动上报；审计日志不出设备 |
| debug 签名 | 你接受未签名/自签安装包 | 重装可能需卸载旧版；不适合上应用商店 |

## 对应 issue-overview 审计（2026-12-22）

| 审计项 | 结论 |
| --- | --- |
| P2-1 全局明文流量 `usesCleartextTraffic="true"` | **维持现状**，理由见上表：`network_security_config` 的 `domain-config` 不支持 CIDR，按私网段放行做不到；真正收口在 `UrlPolicy.check()`——公网 `http://` 存不进配置，`isPrivateHost()` 只认回环/10./192.168./169.254./172.16-31/.local |
| P2-2 自更新需拒同版本与降级 | **已满足**：`UpdateChecker.isNewer()` 逐段比较三段版本号，相等直接返回 `false`，只接受严格更高；安装包另要求 `asset.digest` 或 release 说明里的 `sha256:`，两者都缺就不下不下不装 |
| P3 默认提示写死 `http://192.168.1.10:5000` | 保留为占位示例，未改 |

## 报告问题

发现绕过（尤其是 `UrlPolicy` 的地址判定）请直接开 Issue，附 `adb logcat -s AndroidRuntime` 或审计日志片段（**别贴原文译文**）。
