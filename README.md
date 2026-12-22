# screen-translate-android

安卓端识屏翻译（英→中）。MediaProjection 抓屏 + ML Kit 离线 OCR + 随包 opus-mt 离线翻译 + 悬浮层原位覆盖。

- 独立仓库，独立版本号，独立 CI。**不引用任何其它端的代码**，只读 `screen-translate-spec` 的数据。
- 最低 Android 8.0（API 26），targetSdk 34，arm64。
- 只做英→中。中→英不做（不是给外国人用的）。

## 装

1. 传 `screentranslate-*.apk` 到手机，文件管理器里点安装（允许“未知来源”）。
2. 打开 App → 授权悬浮窗 → 授权通知 → 点“开始识屏” → 系统录屏确认框选“整个屏幕” → 开始。
3. 悬浮球上点开菜单：暂停/继续、术语表、翻译来源、单句自检。

## 功能

| 项 | 说明 |
| --- | --- |
| 识屏 | 每 320ms 抓一帧，OCR 出文本块；离线引擎单帧最多 10 块（ML Kit 回落时 24 块） |
| 覆盖 | 半透明全屏层，按 OCR 框逐块画译文，字号自适应；译文等于原文时不画 |
| 术语 | 内置 155 条（`assets/terms.txt`），支持 `原文 => 译法 \| 错译1, 错译2 @@ 语境正则`；长按悬浮球可添加 |
| 引擎 | 随包 opus-mt-en-zh int8 ONNX（`MtEngine`，完全离线、不联网下载）；可切到自建/LibreTranslate 服务 |
| 回落 | 服务挂了或模型缺失时静默回落 ML Kit；ML Kit 也拿不到模型时保底不画（不吐乱码） |
| 联动 | App 内开 `127.0.0.1:8971` HTTP，给同机网页端同步术语表、借用离线引擎（见下） |
| 热键 | 安卓无全局组合键，走悬浮球（不受系统限制） |

## 离线模型（不入仓）

`app/src/main/assets/mt/` 共 ~110MB，不是源码，被 `.gitignore` 排除。缺它仍能编译，但 `MtEngine.present()` 返回 false，会自动回落到 ML Kit。自己重建时把三个文件放进去：

```
app/src/main/assets/mt/encoder_model_quantized.onnx   # ~53MB
app/src/main/assets/mt/decoder_model_quantized.onnx   # ~60MB
app/src/main/assets/mt/vocab.tsv                      # ~1.9MB，Unigram 词表 + 分数
```

来源：Helsinki-NLP/opus-mt-en-zh 转 ONNX int8（Marian 结构，`input_ids` / `attention_mask` / `encoder_hidden_states` / `encoder_attention_mask` 四个输入名不能改）；`vocab.tsv` 从 `tokenizer.json` 导出，每行 `piece\t分数`，`▁` 作为词首标记。分词不用 sentencepiece，自写 Viterbi（`MtEngine.encode`）。

## 网页联动接口

只监听回环，`MainActivity` 启动时自动拉起，无需开关，无鉴权（同机才能访问）：

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/ping` | `{"app":"screentranslate","ver":"0.3.1","terms":155}` |
| GET | `/terms` | 全部术语，一行 `en => zh` |
| POST | `/term` | `{"en":"...","zh":"..."}` 追加一条，持久化到 `files/terms.txt`；重复提交返回 `duplicate:true` |
| POST | `/translate` | `{"text":"..."}` → `{"text":"...","engine":"opus-mt-int8","ms":481}` |

调试：`adb forward tcp:18971 tcp:8971` 后在电脑上 `curl 127.0.0.1:18971/ping`。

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
# 1) 拉契约仓（只取数据）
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

- 已验证：`assembleDebug` 产出 arm64 包（0.3.1，165MB）；模拟器上 `127.0.0.1:8971` 四个接口实测通（`/term` 增到 156 且 force-stop 重启不丢）；单测（术语向量 12 条 + 地址策略 4 组）全绿。
- 未验证：真机帧率、OCR 耗时、覆盖层对齐、长时间温升。构建机无 KVM，走 TCG，`screencap` 恒黑帧（拍图 3215B 纯黑），所以“屏幕上看到译文”这件事在模拟器上没做成，改用 `am start --es stTestPng` 直接把 PNG 喂管线自检。
- 闪退了请给：`adb logcat -s AndroidRuntime`。

## 许可证

MIT
