#!/usr/bin/env node
/**
 * 把 screen-translate-spec 的术语表同步进本仓库的 assets，并对 MANIFEST.json 的 sha256 做校验。
 * 只搬数据，不搬代码 —— 这就是"共享契约，不共享运行时"。
 *
 * 用法： SPEC_DIR=../screen-translate-spec node tools/sync-spec.mjs
 */
import { createHash } from "node:crypto";
import { readFileSync, writeFileSync, existsSync, mkdirSync } from "node:fs";
import { join, resolve } from "node:path";

const specDir = resolve(process.env.SPEC_DIR || join("..", "screen-translate-spec"));
const manifestPath = join(specDir, "terms", "MANIFEST.json");
if (!existsSync(manifestPath)) {
  console.error(`找不到 ${manifestPath}；先 clone screen-translate-spec 或设 SPEC_DIR`);
  process.exit(1);
}
const manifest = JSON.parse(readFileSync(manifestPath, "utf8"));
const src = join(specDir, "terms", manifest.file || "terms.txt");
const buf = readFileSync(src);
const sha = createHash("sha256").update(buf).digest("hex");
if (sha !== manifest.sha256) {
  console.error(`术语表校验失败：\n  实际 ${sha}\n  期望 ${manifest.sha256}`);
  process.exit(1);
}
const destDir = join("app", "src", "main", "assets");
mkdirSync(destDir, { recursive: true });
const dest = join(destDir, "terms.txt");
writeFileSync(dest, buf);
console.log(`已同步 ${manifest.entries} 条术语（${manifest.raw_lines} 行） → ${dest}（sha256 ${sha.slice(0, 12)}…）`);
