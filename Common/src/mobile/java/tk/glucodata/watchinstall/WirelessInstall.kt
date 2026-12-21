package tk.glucodata.watchinstall

import android.net.ssl.SSLSockets
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import io.github.muntashirakon.adb.WatchPairing
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

@RequiresApi(31)
internal object WirelessInstall {
    private const val ALIAS = "JugglucoNG-watch-install"
    private val lock = Mutex()

    suspend fun install(
        discovery: WatchDiscovery,
        endpoint: InetSocketAddress,
        code: String,
        apk: File,
        progress: (Long) -> Unit,
    ) = lock.withLock {
        require(code.matches(Regex("[0-9]{6}")))
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            // Generation replaces any orphaned key after process death. Never
            // reuse pairing authority for another install or keep the code.
            val pair = KeyPairGenerator.getInstance("RSA", "AndroidKeyStore").run {
                initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .setKeySize(2048).setDigests("SHA-256", "SHA-384", "SHA-512")
                    .setSignaturePaddings("PKCS1", "PSS").build())
                generateKeyPair()
            }
            val identity = Identity(pair.private, store.getCertificate(ALIAS) as X509Certificate)
            val guid = withTimeout(20_000) {
                connected(endpoint) { socket ->
                    identity.tls(socket).use { tls ->
                        val binding = checkNotNull(SSLSockets.exportKeyingMaterial(tls, "adb-label\u0000", null, 64))
                        val password = code.toByteArray() + binding
                        try {
                            WatchPairing.exchange(DataInputStream(tls.inputStream), DataOutputStream(tls.outputStream),
                                password, pair.public as RSAPublicKey)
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
                    identity.tls(socket).use { tls ->
                        apk.inputStream().use { input ->
                            WatchStream(tls.inputStream, tls.outputStream).install(input, apk.length(), progress)
                        }
                    }
                }
            }
        } finally {
            store.deleteEntry(ALIAS)
        }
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

    private class Identity(private val key: PrivateKey, private val cert: X509Certificate) : X509ExtendedKeyManager() {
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
