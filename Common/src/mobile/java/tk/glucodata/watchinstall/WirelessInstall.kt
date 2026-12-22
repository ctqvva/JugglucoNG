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
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Date
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

internal class WatchSetupFailure(val stage: String, cause: Exception) : IOException(cause) {
    // Provider messages can contain endpoint details. Only surface exception
    // types and structured BoringSSL error identifiers in test builds.
    fun diagnostic(): String {
        val causes = generateSequence(cause) { it.cause }.take(6).toList()
        val types = causes.map { it.javaClass.simpleName }.distinct().joinToString(" → ")
        val errors = causes.flatMap { error ->
            Regex("""\berror:([0-9A-Fa-f]{8,16}):""").findAll(error.message.orEmpty())
                .map { it.groupValues[1] }
        }.distinct().take(3)
        val errno = causes.filterIsInstance<android.system.ErrnoException>().firstOrNull()?.errno
        return (listOf(stage, types) + listOfNotNull(errno?.let { "errno=$it" }) + errors).joinToString(" · ")
    }
}

private inline fun <T> setupStep(stage: String, block: () -> T): T = try {
    block()
} catch (e: WatchSetupFailure) {
    throw e
} catch (e: Exception) {
    if (e is CancellationException && e !is TimeoutCancellationException) throw e
    throw WatchSetupFailure(stage, e)
}

/**
 * A watch's advertised connect port can be stale during wireless-debugging
 * startup/re-pairing. Resolve the same authenticated service again, keeping
 * the pairing key and all peer constraints. Only retry failures to open
 * the socket: a TLS, authentication or APK transfer failure must not replay.
 */
internal suspend fun <T> retryAdbConnection(
    resolve: suspend (Set<InetSocketAddress>) -> InetSocketAddress,
    wait: suspend (Long) -> Unit = { delay(it) },
    transfer: suspend (InetSocketAddress) -> T,
): T {
    val refused = linkedSetOf<InetSocketAddress>()
    repeat(3) { attempt ->
        val address = resolve(refused.toSet())
        try {
            return transfer(address)
        } catch (e: WatchSetupFailure) {
            val cause = e.cause
            val socketUnavailable = cause is ConnectException || cause is NoRouteToHostException ||
                cause is SocketTimeoutException
            if (e.stage != "ADB CONNECT" || !socketUnavailable || attempt == 2) throw e
            refused.add(address)
            wait(500L * (attempt + 1))
        }
    }
    error("Unreachable")
}

@RequiresApi(31)
internal object WirelessInstall {
    private const val ALIAS = "JugglucoNG-watch-install"

    suspend fun install(
        discovery: WatchDiscovery,
        endpoint: InetSocketAddress,
        code: String,
        apk: File,
        onPaired: ((Identity, String, String) -> Unit)? = null,
        progress: (Long) -> Unit,
    ): Boolean {
        require(code.matches(Regex("[0-9]{6}")))
        val identity = setupStep("TLS ID") { newIdentity() }
        val guid = timedStep("PAIR CONNECT", 20_000) {
            connected(endpoint) { socket ->
                setupStep("TLS PAIR") { identity.tls(socket) }.use { tls ->
                    val binding = setupStep("TLS EXPORT") {
                        checkNotNull(SSLSockets.exportKeyingMaterial(tls, "adb-label\u0000", null, 64))
                    }
                    val password = code.toByteArray() + binding
                    try {
                        setupStep("PAIR CODE") {
                            WatchPairing.exchange(DataInputStream(tls.inputStream), DataOutputStream(tls.outputStream),
                                password, identity.cert.publicKey as RSAPublicKey)
                        }
                    } finally {
                        password.fill(0)
                    }
                }
            }
        }
        return retryAdbConnection(
            resolve = { avoid -> setupStep("ADB DISCOVERY") { discovery.connect(guid, endpoint, avoid) } },
            transfer = { address ->
                installAt(address, identity, apk, null, onPaired?.let { save ->
                    { pin -> save(identity, guid, pin) }
                }, progress)
            },
        )
    }

    suspend fun installRemembered(
        discovery: WatchDiscovery,
        pairing: WatchAdbPairingStore.Remembered,
        apk: File,
        verifiedPin: suspend (InetSocketAddress) -> String?,
        onRotatedPin: (String) -> Unit,
        progress: (Long) -> Unit,
    ): Boolean {
        return retryAdbConnection(
            resolve = { avoid -> setupStep("ADB DISCOVERY") { discovery.reconnect(pairing.guid, avoid) } },
            transfer = { address ->
                installWithVerifiedRotation(pairing.pin, { verifiedPin(address) }) { pin ->
                    installAt(address, pairing.identity, apk, pin, { installedPin ->
                        if (installedPin != pairing.pin) onRotatedPin(installedPin)
                    }, progress)
                }
            },
        )
    }

    private suspend fun installAt(
        address: InetSocketAddress, identity: Identity, apk: File, expectedPin: String?,
        onInstalled: ((String) -> Unit)?, progress: (Long) -> Unit,
    ): Boolean = timedStep("ADB CONNECT", 300_000) {
        connected(address) { socket ->
            setupStep("ADB STLS") {
                WatchStream(socket.getInputStream(), socket.getOutputStream()).requestTls()
            }
            setupStep("TLS INSTALL") { identity.tls(socket, expectedPin) }.use { tls ->
                progress(0)
                val stream = WatchStream(tls.inputStream, tls.outputStream)
                val launched = try {
                    apk.inputStream().use { input -> stream.install(input, apk.length(), progress) }
                } catch (e: Exception) {
                    throw WatchSetupFailure(stream.stage, e)
                }
                if (onInstalled != null) {
                    val peer = tls.session.peerCertificates.single() as X509Certificate
                    onInstalled(publicKeyPin(peer))
                }
                launched
            }
        }
    }

    private suspend fun <T> timedStep(stage: String, timeout: Long, block: suspend () -> T): T =
        setupStep(stage) { withTimeout(timeout) { block() } }

    // TLS 1.3 client authentication needs RSA-PSS. Conscrypt can request a
    // raw RSA operation for opaque keys, which a restricted AndroidKeyStore
    // key may refuse. Give the TLS provider an ordinary, in-memory key for
    // this attempt only. Both connections must present the very same key.
    internal fun newIdentity(): Identity = identityFor(
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair(),
    )

    internal fun restoreIdentity(privateBytes: ByteArray, publicBytes: ByteArray): Identity {
        val factory = KeyFactory.getInstance("RSA")
        return identityFor(KeyPair(factory.generatePublic(X509EncodedKeySpec(publicBytes)),
            factory.generatePrivate(PKCS8EncodedKeySpec(privateBytes))))
    }

    private fun identityFor(pair: KeyPair): Identity {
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

        fun tls(socket: Socket, expectedPin: String? = null): SSLSocket {
            val trust = AdbCertificates(expectedPin)
            val context = SSLContext.getInstance("TLSv1.3")
            context.init(arrayOf(this), arrayOf(trust), null)
            val tls = context.socketFactory.createSocket(socket, socket.inetAddress.hostAddress, socket.port, true) as SSLSocket
            try {
                tls.enabledProtocols = arrayOf("TLSv1.3")
                tls.startHandshake()
                return tls
            } catch (e: Exception) {
                runCatching { tls.close() }
                throw e
            }
        }
    }

    // ADB generates separate self-signed certificates for pairing and adbd.
    // Neither identifies a watch. Pairing authenticates the TLS exporter, then
    // we restrict adbd to the paired address and authenticated service GUID.
    // This trust manager never participates in HTTPS or app data exchange.
    private fun publicKeyPin(certificate: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded)
            .joinToString("") { "%02x".format(it) }

    private class AdbCertificates(
        private val expectedPin: String?,
    ) : X509TrustManager {
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = error("Client only")
        override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {
            val leaf = chain.single()
            leaf.verify(leaf.publicKey)
            checkWatchValidity(leaf)
            if (expectedPin != null && publicKeyPin(leaf) != expectedPin) {
                throw WatchIdentityChanged()
            }
        }
    }
}

internal class WatchIdentityChanged : CertificateException("The saved watch TLS identity changed")

/** Retry only a changed pin, and only with a fresh pin attested by the already-paired
 * same-app Wear node. A TLS CA hint, DNS-SD name or successful client auth is not proof. */
internal suspend fun <T> installWithVerifiedRotation(
    savedPin: String, verifiedPin: suspend () -> String?, install: suspend (String) -> T,
): T = try {
    install(savedPin)
} catch (e: WatchSetupFailure) {
    if (e.stage != "TLS INSTALL" || generateSequence(e as Throwable) { it.cause }.none { it is WatchIdentityChanged }) throw e
    val current = verifiedPin()?.takeIf { it.matches(Regex("[0-9a-f]{64}")) && it != savedPin } ?: throw e
    install(current)
}

// adbd can mint a certificate at connection time. If the watch clock is
// slightly ahead, wait on the handshake IO thread, then enforce validity
// against the actual clock. Never accept a future or expired certificate.
internal fun checkWatchValidity(
    cert: X509Certificate,
    now: () -> Long = System::currentTimeMillis,
    wait: (Long) -> Unit = Thread::sleep,
) {
    val delay = cert.notBefore.time - now()
    if (delay in 1L..3000L) wait(delay)
    cert.checkValidity(Date(now()))
}
