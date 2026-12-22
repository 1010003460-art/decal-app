package com.wancai.decal

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest

/** 更新服务器 update.json 的内容。apkUrl 已解析成绝对地址。 */
class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val size: Long,
    val sha256: String,
    val notes: String,
)

/**
 * 检查更新 / 下载 APK（纯网络 + 文件，不碰 UI；调用方在后台线程跑，回调抛回主线程由调用方处理）。
 * 更新服务器就是 test/update_server.py 的临时局域网静态服务：GET <base>update.json。
 */
object ApkUpdater {
    private const val PREFS = "decal_update"
    private const val KEY_URL = "update_base_url"
    private const val DISCOVERY_PORT = 8765
    private const val DISCOVERY_MAGIC = "DECAL_DISCOVER_V1"

    /** 规整地址：去空白、缺协议补 http://、保证以 / 结尾。 */
    fun normalizeBase(raw: String): String {
        var t = raw.trim()
        if (t.isEmpty()) return t
        if (!t.contains("://")) t = "http://$t"
        return if (t.endsWith("/")) t else "$t/"
    }

    /** 当前生效的服务器地址：App 里改过就用改过的，否则用打包时写入的默认地址。 */
    fun baseUrl(ctx: Context): String {
        val saved = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_URL, null)
        return normalizeBase(if (!saved.isNullOrBlank()) saved else BuildConfig.UPDATE_BASE_URL)
    }

    fun setBaseUrl(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_URL, normalizeBase(url)).apply()
    }

    /** 局域网 UDP 广播找更新服务（电脑换 Wi-Fi / 改 IP 后也能找到）；找到返回 base，否则 null。 */
    fun discover(timeoutMs: Int = 2200): String? {
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket().apply {
                broadcast = true
                soTimeout = 350
            }
            val msg = DISCOVERY_MAGIC.toByteArray(Charsets.UTF_8)
            val targets = LinkedHashSet<String>()
            targets.add("255.255.255.255")
            try {
                for (ni in NetworkInterface.getNetworkInterfaces()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (ia in ni.interfaceAddresses) {
                        ia.broadcast?.hostAddress?.let { targets.add(it) }
                    }
                }
            } catch (_: Exception) {
            }
            val addrs = targets.mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
            val buf = ByteArray(1024)
            val deadline = System.currentTimeMillis() + timeoutMs
            var nextSend = 0L
            while (System.currentTimeMillis() < deadline) {
                val now = System.currentTimeMillis()
                if (now >= nextSend) {
                    for (a in addrs) {
                        try {
                            sock.send(DatagramPacket(msg, msg.size, a, DISCOVERY_PORT))
                        } catch (_: Exception) {
                        }
                    }
                    nextSend = now + 500
                }
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val j = JSONObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8))
                    if (j.optString("service") == "decal-update") {
                        val b = normalizeBase(j.optString("base", ""))
                        if (b.startsWith("http://") || b.startsWith("https://")) return b
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                sock?.close()
            } catch (_: Exception) {
            }
        }
        return null
    }

    /** 本机局域网 IPv4（报错时帮助判断手机和电脑是否在同一网段）。 */
    fun localIpv4(): String {
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address
                    if (a is Inet4Address && a.isSiteLocalAddress) return a.hostAddress ?: ""
                }
            }
        } catch (_: Exception) {
        }
        return ""
    }

    /** 拉取 <base>update.json；失败抛异常（调用方展示原因）。 */
    fun fetchManifest(base: String): UpdateInfo {
        val conn = (URL(base + "update.json").openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 8000
            setRequestProperty("Cache-Control", "no-cache")
        }
        try {
            val code = conn.responseCode
            if (code != 200) throw RuntimeException("HTTP $code")
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val j = JSONObject(text)
            val apk = j.getString("apk")
            val url = if (apk.startsWith("http://") || apk.startsWith("https://")) apk else base + apk
            return UpdateInfo(
                versionCode = j.getInt("versionCode"),
                versionName = j.optString("versionName", ""),
                apkUrl = url,
                size = j.optLong("size", -1L),
                sha256 = j.optString("sha256", ""),
                notes = j.optString("notes", ""),
            )
        } finally {
            conn.disconnect()
        }
    }

    /** 下载到 dest（先写 .part，校验 sha256 通过再改名）；onProgress(doneBytes, totalBytes)。 */
    fun download(info: UpdateInfo, dest: File, onProgress: (Long, Long) -> Unit) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, dest.name + ".part")
        val conn = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 30000
        }
        try {
            val code = conn.responseCode
            if (code != 200) throw RuntimeException("HTTP $code")
            val total = if (conn.contentLengthLong > 0) conn.contentLengthLong else info.size
            var lastReport = 0L
            conn.inputStream.use { inp ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    onProgress(0L, total)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - lastReport >= 512 * 1024 || (total > 0 && done >= total)) {
                            lastReport = done
                            onProgress(done, total)
                        }
                    }
                    onProgress(done, total)
                }
            }
            if (info.sha256.isNotEmpty()) {
                val got = sha256(tmp)
                if (!got.equals(info.sha256, ignoreCase = true)) {
                    tmp.delete()
                    throw RuntimeException("安装包校验失败（sha256 不匹配）")
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { inp ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
