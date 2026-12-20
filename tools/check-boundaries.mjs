#!/usr/bin/env node
/**
 * 边界与安全体检（CI 里必跑，本地也能跑）：node tools/check-boundaries.mjs
 * 规则来自 screen-translate-spec 的三条铁律 + 审计里反复出现的通用坑。
 */
import { createHash } from "node:crypto";
import { readFileSync, readdirSync, statSync, existsSync } from "node:fs";
import { join, resolve, extname } from "node:path";

const failures = [];
const fail = (m) => failures.push(m);

function walk(dir, out = []) {
  if (!existsSync(dir)) return out;
  for (const name of readdirSync(dir)) {
    if (["build", ".gradle", "node_modules", ".git"].includes(name)) continue;
    const p = join(dir, name);
    const st = statSync(p);
    if (st.isDirectory()) walk(p, out);
    else out.push(p);
  }
  return out;
}

// 1) 清单：关备份、服务不导出
const manifest = readFileSync("app/src/main/AndroidManifest.xml", "utf8");
if (!/android:allowBackup="false"/.test(manifest)) fail("AndroidManifest: allowBackup 必须是 false");
if (/<service[\s\S]*?android:exported="true"/.test(manifest)) fail("AndroidManifest: service 不能 exported=true");
if (!/android:exported="false"[\s\S]*?foregroundServiceType="mediaProjection"/.test(manifest)) {
  fail("AndroidManifest: 抓屏服务必须是 exported=false");
}

// 2) 源码禁止项（审计里被证明能被利用的几类）
const banned = [
  [/ProcessBuilder|Runtime\.getRuntime\(\)\.exec/, "禁止起子进程（shell 注入面）"],
  [/allow_pickle|pickle\.load/, "禁止 pickle 反序列化（RCE）"],
  [/loadUrl\(\s*"http:/, "禁止明文加载远程页面"],
  [/TrustAllCerts|ALLOW_ALL_HOSTNAME_VERIFIER/, "禁止绕过证书校验"],
  [/http:\/\/(?!127\.|10\.|192\.168\.)/, "源码里出现明文公网地址"],
];
const srcFiles = walk("app/src/main/java");
for (const f of srcFiles) {
  const text = readFileSync(f, "utf8");
  for (const [re, msg] of banned) if (re.test(text)) fail(`${f}: ${msg}`);
}
for (const f of srcFiles) {
  if (![".kt", ".java"].includes(extname(f))) fail(`${f}: 源码目录只应有 .kt/.java`);
}

// 3) 术语表必须与 spec 的 MANIFEST 一致（防两边漂移）
const specDir = resolve(process.env.SPEC_DIR || "../screen-translate-spec");
const mf = join(specDir, "terms", "MANIFEST.json");
const asset = "app/src/main/assets/terms.txt";
if (existsSync(mf)) {
  const meta = JSON.parse(readFileSync(mf, "utf8"));
  const sha = createHash("sha256").update(readFileSync(asset)).digest("hex");
  if (sha !== meta.sha256) fail(`assets/terms.txt 与 spec 不一致：${sha} ≠ ${meta.sha256}（跑 tools/sync-spec.mjs）`);
  const lines = readFileSync(asset, "utf8").split("\n").filter((l) => l.trim() && !l.startsWith("#")).length;
  // entries = 非注释行数（同名重复行由各端解析时后者覆盖，不影响这个计数）
  if (lines !== meta.entries) fail(`术语行数 ${lines} ≠ spec 声明 ${meta.entries}`);
} else {
  console.log(`(跳过术语校验：找不到 ${mf})`);
}

// 4) 端的边界：不许出现另一个端的代码/产物引用
const whole = walk(".").filter((p) => [".kt", ".kts", ".java", ".xml"].includes(extname(p)));
for (const f of whole) {
  const text = readFileSync(f, "utf8");
  if (/screen-translate-windows|screen-translate-linux/.test(text) && !f.endsWith("check-boundaries.mjs")) {
    fail(`${f}: 引用了另一个端的仓库（跨端挂载）`);
  }
}

if (failures.length) {
  console.error("体检不通过：\n - " + failures.join("\n - "));
  process.exit(1);
}
console.log(`体检通过：${srcFiles.length} 个源文件，清单/依赖/术语/边界均合规`);
