package com.toolbox.screentranslate

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * 启动前自动更新（契约：spec/schema/update-api.md）。
 *
 * 问 releases/latest → 比版本 → 找名字精确匹配的资产 → 下载到 cache → 校验 sha256 →
 * 交给系统安装器。失败就保持当前版本，不打扰。
 */
object UpdateChecker {

    const val REPO = "114514010/screen-translate-android"
    const val MAX_BYTES = 200L * 1024 * 1024
    const val SKIP_KEY = "update_skip"
    const val SKIP_MS = 7L * 24 * 3600 * 1000

    private val pool = Executors.newSingleThreadExecutor()

    data class Release(
        val version: String,
        val url: String,
        val sha256: String?,
        val notes: String,
    )

    private val ALLOW_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "github-releases.githubusercontent.com",
    )

    /** 只认 https 且落在 GitHub 域名上的下载地址；跳转链最多 2 跳，每跳都校验。 */
    fun urlAllowed(raw: String): Boolean {
        val u = try { URI(raw.trim()) } catch (e: Exception) { return false }
        if ((u.scheme ?: "").lowercase() != "https") return false
        return (u.host ?: "").lowercase() in ALLOW_HOSTS
    }

    // ---- 纯逻辑（可单测） ----

    fun verTuple(v: String): List<Int> {
        val parts = v.trim().removePrefix("v").removePrefix("V").split(".")
        return (0 until 3).map { i ->
            val p = parts.getOrNull(i) ?: "0"
            p.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    fun isNewer(remote: String, local: String): Boolean {
        val a = verTuple(remote)
        val b = verTuple(local)
        for (i in 0 until 3) {
            if (a[i] != b[i]) return a[i] > b[i]
        }
        return false
    }

    fun assetName(version: String) = "screentranslate-$version-arm64.apk"

    fun pickAsset(names: List<String>, version: String): String? =
        names.firstOrNull { it == assetName(version) }

    /** asset.digest 优先，其次 release 说明里的 sha256 行。 */
    fun expectSha(digest: String?, body: String?): String? {
        val d = digest?.trim()?.lowercase()
        if (d != null && d.startsWith("sha256:")) return d.substringAfter(":").trim()
        body?.lineSequence()?.forEach { line ->
            val s = line.trim().lowercase()
            if (s.startsWith("sha256:")) return s.substringAfter(":").trim()
            if (s.contains("sha256") && s.contains("=")) return s.substringAfter("=").trim()
        }
        return null
    }

    // ---- 网络 ----

    private fun getJson(url: String): JSONObject? {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "screentranslate-updater")
            if (conn.responseCode != 200) return null
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            if (text.length > 64 * 1024) return null
            JSONObject(text)
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    fun fetchLatest(currentVersion: String): Release? {
        val obj = getJson("https://api.github.com/repos/$REPO/releases/latest") ?: return null
        val tag = obj.optString("tag_name").ifEmpty { obj.optString("name") }
        if (tag.isEmpty() || !isNewer(tag, currentVersion)) return null
        val version = tag.removePrefix("v").removePrefix("V")
        val assets = obj.optJSONArray("assets") ?: return null
        var url: String? = null
        var digest: String? = null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.optString("name") == assetName(version)) {
                url = a.optString("browser_download_url")
                digest = a.optString("digest").ifEmpty { null }
                break
            }
        }
        if (url.isNullOrEmpty()) return null
        return Release(version, url, expectSha(digest, obj.optString("body")), obj.optString("body"))
    }

    private fun skipped(ctx: Context, version: String): Boolean {
        val raw = ctx.getSharedPreferences("stlx", Context.MODE_PRIVATE)
            .getString(SKIP_KEY, "") ?: ""
        val parts = raw.split("|")
        if (parts.size != 2 || parts[0] != version) return false
        return System.currentTimeMillis() < (parts[1].toLongOrNull() ?: 0L)
    }

    private fun skip(ctx: Context, version: String) {
        ctx.getSharedPreferences("stlx", Context.MODE_PRIVATE).edit()
            .putString(SKIP_KEY, version + "|" + (System.currentTimeMillis() + SKIP_MS))
            .apply()
    }

    fun download(ctx: Context, rel: Release): File? {
        if (!urlAllowed(rel.url)) return null
        val out = File(ctx.cacheDir, "update-" + rel.version + ".apk")
        var got = 0L
        var target = rel.url
        var conn = URL(target).openConnection() as HttpURLConnection
        try {
            var hops = 0
            while (true) {
                conn.connectTimeout = 8000
                conn.readTimeout = 20000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", "screentranslate-updater")
                val code = conn.responseCode
                if (code in 300..399) {
                    val next = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (next == null || hops++ >= 2) return null
                    target = if (next.startsWith("http")) next else URI(target).resolve(next).toString()
                    if (!urlAllowed(target)) return null
                    conn = URL(target).openConnection() as HttpURLConnection
                    continue
                }
                if (code != 200) return null
                break
            }
            conn.inputStream.use { input ->
                FileOutputStream(out).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        got += n
                        if (got > MAX_BYTES) {
                            out.delete()
                            return null
                        }
                        fos.write(buf, 0, n)
                    }
                }
            }
        } catch (e: Exception) {
            out.delete()
            return null
        } finally {
            conn.disconnect()
        }
        val want = rel.sha256
        if (want == null) {          // 没有校验和就不装
            out.delete()
            return null
        }
        if (sha256(out) != want) {
            out.delete()
            return null
        }
        return out
    }

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun install(ctx: Context, apk: File) {
        val uri: Uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".updates", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
    }

    // ---- 启动前询问 ----

    fun checkOnStart(act: Activity, currentVersion: String) {
        pool.execute {
            val rel = try {
                fetchLatest(currentVersion)
            } catch (e: Exception) {
                null
            } ?: return@execute
            if (skipped(act, version = rel.version)) return@execute
            act.runOnUiThread { prompt(act, rel, currentVersion) }
        }
    }

    private fun prompt(act: Activity, rel: Release, current: String) {
        AlertDialog.Builder(act)
            .setTitle("发现新版本 " + rel.version)
            .setMessage("当前 " + current + "。\n\n" + rel.notes.take(300))
            .setPositiveButton("更新") { _, _ ->
                Toast.makeText(act, "正在下载…", Toast.LENGTH_SHORT).show()
                pool.execute {
                    val apk = download(act, rel)
                    act.runOnUiThread {
                        if (apk == null) {
                            Toast.makeText(act, "下载或校验失败，保持当前版本", Toast.LENGTH_LONG).show()
                        } else {
                            install(act, apk)
                        }
                    }
                }
            }
            .setNeutralButton("7 天内不再问") { _, _ -> skip(act, rel.version) }
            .setNegativeButton("以后", null)
            .show()
    }
}
