package dev.fit3.koreader

import android.content.Context
import android.net.ConnectivityManager
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object KoReaderDiscovery {

    data class SubnetTarget(
        val interfaceName: String,
        val localIp: String,
        val prefixLength: Int,
        val scanBasePrefix: String, // e.g. "192.168.1"
        val hosts: List<String>,
    ) {
        val displayCidr: String get() = "$scanBasePrefix.0/24"
    }

    data class FoundHost(
        val ip: String,
        val port: Int,
        val verifiedStrong: Boolean,
        val preview: String,
    )

    data class ScanResult(
        val subnetsScanned: List<String>,
        val found: List<FoundHost>,
        val error: String? = null,
    )

    private const val MAX_PARALLEL_THREADS = 32
    private const val TCP_CONNECT_TIMEOUT_MS = 250
    private const val HTTP_PROBE_TIMEOUT_MS = 700
    private const val MAX_BODY_READ_BYTES = 4096

    private val IGNORED_IFACE_PREFIXES = listOf("lo", "rmnet", "ccmni", "tun", "ppp", "tap", "p2p", "dummy")

    /**
     * Collects active local IPv4 /24 scan ranges from both the active network (Wi-Fi/Ethernet)
     * and local interfaces (e.g. Android mobile hotspot `ap0` / `swlan0` / `wlan1`).
     * Does not require Location permission.
     */
    fun getLocalSubnets(context: Context): List<SubnetTarget> {
        val result = LinkedHashMap<String, SubnetTarget>()

        // 1. Active network via ConnectivityManager (covers Wi-Fi, Ethernet, etc.)
        try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val lp = cm?.getLinkProperties(cm.activeNetwork)
            if (lp != null) {
                val iface = lp.interfaceName ?: "active"
                if (!isIgnoredInterface(iface)) {
                    for (la in lp.linkAddresses) {
                        val addr = la.address
                        if (addr is Inet4Address && isUsablePrivateIpv4(addr)) {
                            val target = buildTarget(iface, addr.hostAddress ?: continue, la.prefixLength)
                            result.putIfAbsent(target.scanBasePrefix, target)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        // 2. Enumerate NetworkInterfaces (essential fallback for mobile hotspot / multi-NIC setups)
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name ?: continue
                if (isIgnoredInterface(name)) continue
                for (ia in ni.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && isUsablePrivateIpv4(addr)) {
                        val ip = addr.hostAddress ?: continue
                        val target = buildTarget(name, ip, ia.networkPrefixLength.toInt())
                        result.putIfAbsent(target.scanBasePrefix, target)
                    }
                }
            }
        } catch (_: Exception) {
        }

        return result.values.toList()
    }

    internal fun buildTarget(interfaceName: String, localIp: String, prefixLength: Int): SubnetTarget {
        val octets = localIp.split('.')
        val base = if (octets.size == 4) "${octets[0]}.${octets[1]}.${octets[2]}" else "192.168.0"
        val selfLast = octets.getOrNull(3)?.toIntOrNull() ?: -1

        // For /25../30 subnets scan only the exact host range; for /24 or larger (/16, /20) scan the local /24 block.
        val (startHost, endHost) = if (prefixLength in 25..30 && octets.size == 4) {
            val hostBits = 32 - prefixLength
            val blockSize = 1 shl hostBits
            val blockStart = (selfLast / blockSize) * blockSize
            (blockStart + 1) to (blockStart + blockSize - 2)
        } else {
            1 to 254
        }

        val hosts = ArrayList<String>(254)
        for (i in startHost..endHost) {
            if (i != selfLast) hosts.add("$base.$i")
        }
        return SubnetTarget(
            interfaceName = interfaceName,
            localIp = localIp,
            prefixLength = prefixLength,
            scanBasePrefix = base,
            hosts = hosts,
        )
    }

    internal fun isIgnoredInterface(name: String): Boolean {
        val lower = name.lowercase()
        return IGNORED_IFACE_PREFIXES.any { lower.startsWith(it) }
    }

    internal fun isUsablePrivateIpv4(addr: Inet4Address): Boolean {
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) return false
        return addr.isSiteLocalAddress
    }

    internal fun looksLikeKoReaderBody(body: String): Boolean {
        val lower = body.lowercase()
        return lower.contains("koreader") ||
            lower.contains("httpinspector") ||
            (lower.contains("\"event\"") || lower.contains("/event")) &&
            (lower.contains("device") || lower.contains("ui"))
    }

    /**
     * Scans active local subnet(s) on [port] and probes open hosts with read-only HTTP GETs
     * to locate KOReader HTTP Inspector without triggering any page-turn or light event.
     */
    fun discover(
        context: Context,
        port: Int,
        excludeIp: String = "",
        stopAtFirstStrong: Boolean = false,
        isCancelled: (() -> Boolean)? = null,
        onProgress: ((String) -> Unit)? = null,
    ): ScanResult {
        if (port !in 1..65535) {
            return ScanResult(emptyList(), emptyList(), error = "Cổng không hợp lệ ($port)")
        }

        val subnets = getLocalSubnets(context)
        if (subnets.isEmpty()) {
            return ScanResult(emptyList(), emptyList(), error = "Không tìm thấy mạng Wi-Fi / Hotspot nội bộ.")
        }

        val subnetLabels = subnets.map { "${it.displayCidr} (${it.interfaceName})" }
        val pool = Executors.newFixedThreadPool(MAX_PARALLEL_THREADS)
        val found = ArrayList<FoundHost>()

        try {
            for (subnet in subnets) {
                if (isCancelled?.invoke() == true) {
                    return ScanResult(subnetLabels, found, error = "Đã hủy quét.")
                }
                onProgress?.invoke("Đang quét ${subnet.displayCidr}:$port...")
                val candidates = if (excludeIp.isBlank()) subnet.hosts else subnet.hosts.filter { it != excludeIp }
                val openIps = ArrayList<String>()

                val tasks = candidates.map { ip ->
                    Callable<String?> {
                        if (isCancelled?.invoke() == true) return@Callable null
                        if (isPortOpen(ip, port, TCP_CONNECT_TIMEOUT_MS)) ip else null
                    }
                }
                val futures = pool.invokeAll(tasks, 12, TimeUnit.SECONDS)
                if (isCancelled?.invoke() == true) {
                    return ScanResult(subnetLabels, found, error = "Đã hủy quét.")
                }
                for (f in futures) {
                    if (f.isDone && !f.isCancelled) {
                        val ip = try {
                            f.get()
                        } catch (_: Exception) {
                            null
                        }
                        if (ip != null) openIps.add(ip)
                    }
                }

                if (openIps.isNotEmpty()) {
                    onProgress?.invoke("Kiểm tra ${openIps.size} thiết bị mở cổng $port...")
                }

                for (ip in openIps) {
                    if (isCancelled?.invoke() == true) {
                        return ScanResult(subnetLabels, found, error = "Đã hủy quét.")
                    }
                    val hit = probeKoReader(ip, port)
                    if (hit != null) {
                        found.add(hit)
                        if (stopAtFirstStrong && hit.verifiedStrong) {
                            break
                        }
                    }
                }
                if (stopAtFirstStrong && found.any { it.verifiedStrong }) break
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return ScanResult(subnetLabels, found, error = "Đã hủy quét.")
        } finally {
            pool.shutdownNow()
        }

        // Prefer strongly verified KOReader responses first.
        found.sortByDescending { it.verifiedStrong }
        return ScanResult(subnetLabels, found)
    }

    private fun isPortOpen(ip: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        } catch (_: IOException) {
            false
        }
    }

    /** Strictly read-only HTTP probe against `/koreader/` (never triggers events). */
    private fun probeKoReader(ip: String, port: Int): FoundHost? {
        val (code, body) = httpReadSmall("http://$ip:$port/koreader/", HTTP_PROBE_TIMEOUT_MS)
        if (code !in 200..299) return null

        if (looksLikeKoReaderBody(body)) {
            val snippet = body.replace(Regex("\\s+"), " ").trim().take(60)
            return FoundHost(ip = ip, port = port, verifiedStrong = true, preview = snippet)
        }

        // Secondary check to reject generic SPA catch-all servers (which return 200 for any path).
        val (bogusCode, _) = httpReadSmall("http://$ip:$port/__fit3_kr_probe_404__", HTTP_PROBE_TIMEOUT_MS)
        if (bogusCode == 404 || bogusCode == 400) {
            val snippet = body.replace(Regex("\\s+"), " ").trim().take(60)
            return FoundHost(ip = ip, port = port, verifiedStrong = false, preview = snippet)
        }
        return null
    }

    private fun httpReadSmall(urlString: String, timeoutMs: Int): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                setRequestProperty("Connection", "close")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream != null) {
                stream.use { s ->
                    val buf = ByteArray(MAX_BODY_READ_BYTES)
                    var total = 0
                    while (total < buf.size) {
                        val n = s.read(buf, total, buf.size - total)
                        if (n <= 0) break
                        total += n
                    }
                    String(buf, 0, total, Charsets.UTF_8)
                }
            } else {
                ""
            }
            code to body
        } catch (_: IOException) {
            -1 to ""
        } finally {
            conn?.disconnect()
        }
    }
}
