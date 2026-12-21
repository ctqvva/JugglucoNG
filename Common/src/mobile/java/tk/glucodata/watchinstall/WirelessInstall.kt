package tk.glucodata.watchinstall

import android.net.ssl.SSLSockets
import androidx.annotation.RequiresApi
import io.github.muntashirakon.adb.WatchPairing
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Date
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

internal class WatchTlsFailure(val stage: String, cause: Exception) : IOException(cause) {
    // Provider messages can contain endpoint details. Only surface exception
    // types and structured BoringSSL error identifiers in test builds.
    fun diagnostic(): String {
        val causes = generateSequence(cause) { it.cause }.take(6).toList()
        val types = causes.map { it.javaClass.simpleName }.distinct().joinToString(" → ")
        val errors = causes.flatMap { error ->
            Regex("""\berror:([0-9A-Fa-f]{8,16}):""").findAll(error.message.orEmpty())
                .map { it.groupValues[1] }
        }.distinct().take(3)
        return (listOf(stage, types) + errors).joinToString(" · ")
    }
}

private inline fun <T> tlsStep(stage: String, block: () -> T): T = try {
    block()
} catch (e: Exception) {
    throw WatchTlsFailure(stage, e)
}

@RequiresApi(31)
internal object WirelessInstall {
    private const val ALIAS = "JugglucoNG-watch-install"

    suspend fun install(
        discovery: WatchDiscovery,
        endpoint: InetSocketAddress,
        code: String,
        apk: File,
        progress: (Long) -> Unit,
    ) {
        require(code.matches(Regex("[0-9]{6}")))
        val identity = tlsStep("TLS ID") { newIdentity() }
        val guid = withTimeout(20_000) {
            connected(endpoint) { socket ->
                tlsStep("TLS PAIR") { identity.tls(socket) }.use { tls ->
                    val binding = tlsStep("TLS EXPORT") {
                        checkNotNull(SSLSockets.exportKeyingMaterial(tls, "adb-label\u0000", null, 64))
                    }
                    val password = code.toByteArray() + binding
                    try {
                        WatchPairing.exchange(DataInputStream(tls.inputStream), DataOutputStream(tls.outputStream),
                            password, identity.cert.publicKey as RSAPublicKey)
                    } finally {
                        password.fill(0)
                    }
                }
            }
        }
        val address = discovery.connect(guid, endpoint)
        withTimeout(300_000) {
            connected(address) { socket ->
                WatchStream(socket.getInputStream(), socket.getOutputStream()).requestTls()
                tlsStep("TLS INSTALL") { identity.tls(socket) }.use { tls ->
                    apk.inputStream().use { input ->
                        WatchStream(tls.inputStream, tls.outputStream).install(input, apk.length(), progress)
                    }
                }
            }
        }
    }

    // TLS 1.3 client authentication needs RSA-PSS. Conscrypt can request a
    // raw RSA operation for opaque keys, which a restricted AndroidKeyStore
    // key may refuse. Give the TLS provider an ordinary, in-memory key for
    // this attempt only. Both connections must present the very same key.
    internal fun newIdentity(): Identity {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val name = X500Name("CN=JugglucoNG")
        val now = System.currentTimeMillis()
        val certificate = JcaX509v3CertificateBuilder(
            name, BigInteger.valueOf(now), Date(now - 60_000), Date(now + 3_600_000), name, pair.public,
        ).build(JcaContentSignerBuilder("SHA256withRSA").build(pair.private))
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(certificate.encoded.inputStream()) as X509Certificate
        return Identity(pair.private, cert)
    }

    // Closing the socket interrupts both blocked reads and stalled APK writes.
    private suspend fun <T> connected(address: InetSocketAddress, block: (Socket) -> T): T = coroutineScope {
        suspendCancellableCoroutine { continuation ->
            val socket = Socket()
            continuation.invokeOnCancellation { runCatching { socket.close() } }
            launch(Dispatchers.IO) {
                continuation.resumeWith(runCatching {
                    socket.use {
                        it.soTimeout = 30_000
                        it.connect(address, 8_000)
                        block(it)
                    }
                })
            }
        }
    }

    internal class Identity(private val key: PrivateKey, internal val cert: X509Certificate) : X509ExtendedKeyManager() {
        override fun chooseEngineClientAlias(types: Array<String>?, issuers: Array<Principal>?, engine: SSLEngine?) = ALIAS
        override fun chooseClientAlias(types: Array<String>?, issuers: Array<Principal>?, socket: Socket?) = ALIAS
        override fun getClientAliases(type: String?, issuers: Array<Principal>?) = arrayOf(ALIAS)
        override fun getCertificateChain(alias: String?) = arrayOf(cert)
        override fun getPrivateKey(alias: String?) = key
        override fun chooseServerAlias(type: String?, issuers: Array<Principal>?, socket: Socket?) = null
        override fun getServerAliases(type: String?, issuers: Array<Principal>?) = null

        fun tls(socket: Socket): SSLSocket {
            val context = SSLContext.getInstance("TLSv1.3")
            context.init(arrayOf(this), arrayOf(AdbCertificates), null)
            return (context.socketFactory.createSocket(socket, socket.inetAddress.hostAddress, socket.port, true) as SSLSocket).apply {
                enabledProtocols = arrayOf("TLSv1.3")
                startHandshake()
            }
        }
    }

    // ADB generates separate self-signed certificates for pairing and adbd.
    // Neither identifies a watch. Pairing authenticates the TLS exporter, then
    // we restrict adbd to the paired address and authenticated service GUID.
    // This trust manager never participates in HTTPS or app data exchange.
    private object AdbCertificates : X509TrustManager {
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = error("Client only")
        override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {
            val leaf = chain.single()
            leaf.checkValidity()
            leaf.verify(leaf.publicKey)
        }
    }
}
