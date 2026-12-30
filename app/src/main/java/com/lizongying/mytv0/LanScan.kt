package com.lizongying.mytv0

import android.util.Log
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 局域网直播源自动发现
 *
 * 触发条件：设置里没有任何视频源（SP.sources 为空）时，应用启动后在后台扫一遍本机所在网段，
 * 找到家里的 IPTV 盒子（N1：iptv-relay 监听 8091，电视端入口；静态清单 8090 → /live.m3u），
 * 把形如 http://192.168.x.y:8091/ 的 m3u 地址作为视频源。
 *
 * 设计：
 *  - 只扫本机 /24 网段的 1-254，不做更大范围扫描
 *  - 两个端口各扫一遍，找到就停
 *  - connectTimeout 400ms / readTimeout 1200ms，64 线程并发；端口没开的 IP 会秒拒
 *  - 判定成功的依据：HTTP 200 且响应正文以 #EXTM3U 开头（或 content-type 含 mpegurl）
 */
object LanScan {
    private const val TAG = "LanScan"
    private const val CONNECT_TIMEOUT_MS = 400
    private const val READ_TIMEOUT_MS = 1200
    private const val THREADS = 64

    /**
     * (端口, 路径) 探测目标，按优先级排。
     *  8091 → N1 上的 iptv-relay：任何常见路径（含 /）都直接吐 m3u
     *  8090 → N1 上的静态目录服务：根路径是目录列表，要取 /live.m3u
     */
    private val TARGETS = listOf(
        8091 to "/",
        8090 to "/live.m3u",
    )

    private fun localIPv4(): List<Inet4Address> {
        val out = mutableListOf<Inet4Address>()
        try {
            val list = NetworkInterface.getNetworkInterfaces() ?: return out
            for (ni in list) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.inetAddresses) {
                    if (ia is Inet4Address && !ia.isLoopbackAddress && ia.isSiteLocalAddress) {
                        out.add(ia)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "localIPv4 $e")
        }
        return out.distinct()
    }

    private fun probe(host: String, port: Int, path: String): Boolean {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("http://$host:$port$path").openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "my-tv-0")
            }
            if (conn.responseCode != 200) return false
            val contentType = conn.contentType ?: ""
            val stream = conn.inputStream
            val buf = ByteArray(16)
            val n = try {
                stream.read(buf)
            } finally {
                stream.close()
            }
            if (n <= 0) return false
            val head = String(buf, 0, n)
            return head.startsWith("#EXTM3U") || contentType.contains("mpegurl", ignoreCase = true)
        } catch (e: Exception) {
            return false
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 扫描本机所在 /24 网段，返回找到的第一个直播源地址（形如 http://192.168.1.42:8091/）。
     * 找不到返回 null。最坏耗时约 5~8 秒（无响应的 IP 靠 connectTimeout 兜底）。
     */
    fun discover(): String? {
        val locals = localIPv4()
        if (locals.isEmpty()) {
            Log.i(TAG, "no local IPv4, skip")
            return null
        }

        val pool = Executors.newFixedThreadPool(THREADS)
        val found = AtomicReference<String?>(null)
        try {
            for (la in locals) {
                val prefix = la.hostAddress.substringBeforeLast(".")
                for ((port, path) in TARGETS) {
                    if (found.get() != null) break
                    val latch = CountDownLatch(254)
                    for (i in 1..254) {
                        val ip = "$prefix.$i"
                        pool.execute {
                            try {
                                if (found.get() == null && probe(ip, port, path)) {
                                    val url = "http://$ip:$port$path"
                                    if (found.compareAndSet(null, url)) {
                                        Log.i(TAG, "found $url")
                                    }
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "scan $ip:$port $e")
                            } finally {
                                latch.countDown()
                            }
                        }
                    }
                    latch.await(20, TimeUnit.SECONDS)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "discover $e")
        } finally {
            pool.shutdownNow()
        }
        return found.get()
    }
}
