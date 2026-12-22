package tk.glucodata

import android.content.Context
import android.provider.Settings
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Read-only proof of the current adbd certificate on this physical Wear node.
 * The caller uses the existing same-package/signature Data Layer request, not
 * DNS-SD trust. Never connect to a remote address or present a client key;
 * the certificate probe stops before authentication or any ADB command.
 */
internal object WearAdbPeerProof {
    private const val REQUEST: Byte = 2
    private const val TIMEOUT_MS = 1500

    fun request(endpoint: InetSocketAddress): ByteArray? {
        val ip = endpoint.address ?: return null
        if (!localNetworkAddress(ip) || endpoint.port !in 1024..65535) return null
        return ByteBuffer.allocate(3 + ip.address.size).put(REQUEST)
            .putShort(endpoint.port.toShort()).put(ip.address).array()
    }

    fun isRequest(data: ByteArray) = data.size in listOf(7, 19) && data[0] == REQUEST

    fun decodeEndpoint(data: ByteArray): InetSocketAddress? {
        if (!isRequest(data)) return null
        val port = ByteBuffer.wrap(data, 1, 2).short.toInt() and 0xffff
        val ip = InetAddress.getByAddress(data.copyOfRange(3, data.size))
        if (port !in 1024..65535 || !localNetworkAddress(ip)) return null
        return InetSocketAddress(ip, port)
    }

    private fun localNetworkAddress(ip: InetAddress) =
        !ip.isLoopbackAddress && !ip.isMulticastAddress && (ip.isSiteLocalAddress || ip.isLinkLocalAddress)

    fun decodePin(data: ByteArray): String? =
        data.takeIf { it.size == 32 }?.joinToString("") { "%02x".format(it) }

    fun respond(context: Context, data: ByteArray): ByteArray? = runCatching {
        if (Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) != 1) return null
        val endpoint = decodeEndpoint(data) ?: return null
        // Match an address assigned to this watch. Retain the local interface's
        // scoped InetAddress for IPv6 link-local addresses. No DNS resolution.
        val local = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it.address.contentEquals(endpoint.address.address) } ?: return null
        Socket().use { socket ->
            socket.soTimeout = TIMEOUT_MS
            socket.connect(InetSocketAddress(local, endpoint.port), TIMEOUT_MS)
            requestAdbTls(socket.getInputStream(), socket.getOutputStream())
            certificatePin(socket)
        }
    }.getOrNull()

    internal fun certificatePin(socket: Socket): ByteArray? {
        var pin: ByteArray? = null
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = error("Client only")
            override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {
                val leaf = chain.single()
                leaf.verify(leaf.publicKey)
                // TLS CertificateVerify is not complete at this point. The
                // phone subsequently verifies possession of this key in TLS.
                pin = MessageDigest.getInstance("SHA-256").digest(leaf.publicKey.encoded)
                throw CertificateException("Read-only local certificate probe")
            }
        }
        val context = SSLContext.getInstance("TLSv1.3")
        context.init(emptyArray(), arrayOf(trust), null)
        (context.socketFactory.createSocket(socket, socket.inetAddress.hostAddress, socket.port, true) as SSLSocket).use {
            it.enabledProtocols = arrayOf("TLSv1.3")
            runCatching { it.startHandshake() }
        }
        return pin
    }
}

/** ADB connection prelude, shared with the mobile installer. No plaintext fallback. */
internal fun requestAdbTls(input: InputStream, output: OutputStream) {
    fun send(name: String, arg0: Int, arg1: Int, body: ByteArray = byteArrayOf()) {
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        header.put(name.toByteArray()).putInt(arg0).putInt(arg1).putInt(body.size)
        header.putInt(if (name == "CNXN") body.sumOf { it.toInt() and 255 } else 0)
        header.putInt(header.getInt(0).inv())
        output.write(header.array())
        output.write(body)
        output.flush()
    }
    send("CNXN", 0x01000001, 1024 * 1024, "host::\u0000".toByteArray())
    val header = ByteBuffer.wrap(ByteArray(24).also(DataInputStream(input)::readFully)).order(ByteOrder.LITTLE_ENDIAN)
    val command = header.int
    val arg0 = header.int
    header.int // arg1
    val size = header.int
    val checksum = header.int
    check(header.int == command.inv() && header.array().decodeToString(0, 4) == "STLS" &&
        arg0 == 0x01000000 && size == 0 && checksum == 0)
    send("STLS", 0x01000000, 0)
}
