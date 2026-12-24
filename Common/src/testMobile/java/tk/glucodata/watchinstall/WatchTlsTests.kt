package tk.glucodata.watchinstall

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import org.junit.Assert.*
import org.junit.Test

class WatchTlsTests {
    @Test fun waitsOnlyForSmallClockSkewAndStillRequiresAValidCertificate() {
        val cert = WirelessInstall.newIdentity().cert
        val start = cert.notBefore.time
        var clock = start - 1500
        checkWatchValidity(cert, { clock }) { clock += it }
        assertEquals(start, clock)
        for (ahead in listOf(1L, 3001L)) {
            assertThrows(java.security.cert.CertificateNotYetValidException::class.java) {
                checkWatchValidity(cert, { start - ahead }) { assertTrue(ahead <= 3000) }
            }
        }
        assertThrows(java.security.cert.CertificateExpiredException::class.java) {
            checkWatchValidity(cert, { cert.notAfter.time + 1 }) { fail() }
        }
    }

    @Test fun diagnosticsExposeProviderErrorCodesWithoutRawMessages() {
        val failure = SSLHandshakeException("192.168.1.1:11111, error:1000007d:SSL routines")
        failure.initCause(java.security.SignatureException("private detail 123456"))
        assertEquals("TLS PAIR · SSLHandshakeException → SignatureException · 1000007d",
            WatchSetupFailure("TLS PAIR", failure).diagnostic())
    }

    @Test fun retriesOnlyTheUnavailableAdbSocketWithFreshDiscovery() = kotlinx.coroutines.runBlocking {
        var discoveries = 0
        val ports = mutableListOf<Int>()
        val delays = mutableListOf<Long>()
        val installed = retryAdbConnection(
            resolve = { refused ->
                assertEquals(ports.toSet(), refused.map { it.port }.toSet())
                java.net.InetSocketAddress("192.168.1.3", 37000 + ++discoveries)
            },
            wait = { delays.add(it); Unit },
        ) { endpoint ->
            ports.add(endpoint.port)
            if (ports.size == 1) throw WatchSetupFailure("ADB CONNECT", java.net.ConnectException())
            true
        }
        assertTrue(installed)
        assertEquals(listOf(37001, 37002), ports)
        assertEquals(listOf(500L), delays)
        assertEquals(2, discoveries)
    }

    @Test fun neverRetriesTlsOrAnApkTransferFailure() = kotlinx.coroutines.runBlocking {
        for (stage in listOf("TLS INSTALL", "ADB STLS", "APK WRITE")) {
            var discoveries = 0
            try {
                retryAdbConnection(
                    resolve = { discoveries++; java.net.InetSocketAddress("192.168.1.3", 37001) },
                    wait = { fail("Unexpected retry") },
                ) { throw WatchSetupFailure(stage, java.net.ConnectException()) }
                fail("Expected failure")
            } catch (e: WatchSetupFailure) {
                assertEquals(stage, e.stage)
            }
            assertEquals(1, discoveries)
        }
    }

    @Test fun adbSocketRetriesAreBounded() = kotlinx.coroutines.runBlocking {
        var discoveries = 0
        try {
            retryAdbConnection(
                resolve = { discoveries++; java.net.InetSocketAddress("192.168.1.3", 37001) },
                wait = {},
            ) { throw WatchSetupFailure("ADB CONNECT", java.net.ConnectException()) }
            fail("Expected failure")
        } catch (e: WatchSetupFailure) {
            assertEquals("ADB CONNECT", e.stage)
        }
        assertEquals(3, discoveries)
    }

    @Test fun rememberedIdentityRestoresTheSameAdbKey() {
        val original = WirelessInstall.newIdentity()
        val restored = WirelessInstall.restoreIdentity(
            original.getPrivateKey("").encoded, original.cert.publicKey.encoded,
        )
        assertEquals(original.cert.publicKey, restored.cert.publicKey)
        assertArrayEquals(original.getPrivateKey("").encoded, restored.getPrivateKey("").encoded)
    }

    @Test fun changedServerKeyRequiresAnIndependentlyVerifiedPin() {
        val client = WirelessInstall.newIdentity()
        val previous = WirelessInstall.newIdentity()
        val server = WirelessInstall.newIdentity()
        fun fingerprint(cert: java.security.cert.X509Certificate) =
            java.security.MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded)
                .joinToString("") { "%02x".format(it) }
        val pass = CharArray(0)
        val keys = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("server", server.getPrivateKey("server"), pass, arrayOf(server.cert))
        }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keys, pass)
        }.keyManagers
        // The server explicitly advertises the client's public key. It is
        // still rejected when its server key differs from the saved pin.
        val now = System.currentTimeMillis()
        val issuerName = org.bouncycastle.asn1.x500.X500Name("O=AdbKey-0,CN=${fingerprint(client.cert)}")
        val issuer = java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(
            org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(
                issuerName, java.math.BigInteger.ONE, java.util.Date(now - 60_000),
                java.util.Date(now + 600_000), issuerName, client.cert.publicKey,
            ).build(org.bouncycastle.operator.jcajce.JcaContentSignerBuilder("SHA256withRSA")
                .build(client.getPrivateKey(""))).encoded.inputStream()
        ) as java.security.cert.X509Certificate
        val trust = object : javax.net.ssl.X509TrustManager {
            override fun getAcceptedIssuers() = arrayOf(issuer)
            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, type: String) {
                if (chain.single().publicKey != client.cert.publicKey) throw java.security.cert.CertificateException()
            }
            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, type: String) = Unit
        }
        val tls = SSLContext.getInstance("TLSv1.3").apply { init(keyManagers, arrayOf(trust), null) }
        val host = InetAddress.getLoopbackAddress()
        for ((pin, succeeds) in listOf(fingerprint(previous.cert) to false, fingerprint(server.cert) to true)) {
            ServerSocket(0, 1, host).use { listener ->
                listener.soTimeout = 5_000
                val result = FutureTask {
                    val raw = listener.accept()
                    (tls.socketFactory.createSocket(raw, host.hostAddress, raw.port, true) as SSLSocket).use { peer ->
                        peer.useClientMode = false
                        peer.needClientAuth = true
                        peer.soTimeout = 5_000
                        peer.startHandshake()
                        peer.outputStream.write(42)
                        peer.session.peerCertificates.single()
                    }
                }
                Thread(result).start()
                Socket(host, listener.localPort).use { raw ->
                    raw.soTimeout = 5_000
                    if (succeeds) client.tls(raw, pin).use { socket ->
                        assertEquals(42, socket.inputStream.read())
                        assertEquals(server.cert, socket.session.peerCertificates.single())
                    } else {
                        val error = assertThrows(Exception::class.java) { client.tls(raw, pin).close() }
                        assertTrue(generateSequence(error as Throwable) { it.cause }.any { it is WatchIdentityChanged })
                    }
                }
                if (succeeds) assertEquals(client.cert, result.get(5, TimeUnit.SECONDS))
                else runCatching { result.get(5, TimeUnit.SECONDS) }
            }
        }
        // The certificate probe itself never supplies the remembered client key.
        ServerSocket(0, 1, host).use { listener ->
            listener.soTimeout = 5_000
            val result = FutureTask {
                val raw = listener.accept()
                (tls.socketFactory.createSocket(raw, host.hostAddress, raw.port, true) as SSLSocket).use { peer ->
                    peer.useClientMode = false
                    peer.needClientAuth = true
                    peer.soTimeout = 5_000
                    peer.startHandshake()
                }
            }
            Thread(result).start()
            Socket(host, listener.localPort).use { raw ->
                raw.soTimeout = 5_000
                assertEquals(fingerprint(server.cert), tk.glucodata.WearAdbPeerProof.decodePin(
                    checkNotNull(tk.glucodata.WearAdbPeerProof.certificatePin(raw))))
            }
            assertThrows(java.util.concurrent.ExecutionException::class.java) { result.get(5, TimeUnit.SECONDS) }
        }
    }

    @Test fun rotationOnlyRetriesWithAnAttestedPinAndNeverForOtherFailures() = kotlinx.coroutines.runBlocking {
        val old = "a".repeat(64)
        val current = "b".repeat(64)
        for (attested in listOf(null, "unverified", old, current)) {
            val attempts = mutableListOf<String>()
            val result = runCatching {
                installWithVerifiedRotation(old, { attested }) { pin ->
                    attempts.add(pin)
                    if (pin == old) throw WatchSetupFailure("TLS INSTALL", WatchIdentityChanged())
                    true
                }
            }
            assertEquals(attested == current, result.getOrDefault(false))
            assertEquals(if (attested == current) listOf(old, current) else listOf(old), attempts)
        }
        var tried = false
        val failure = runCatching {
            installWithVerifiedRotation(old, { tried = true; current }) {
                throw WatchSetupFailure("APK WRITE", java.io.IOException())
            }
        }
        assertTrue(failure.isFailure)
        assertFalse(tried)
    }

    @Test fun proofRequestOnlyAcceptsLocalNetworkEndpointsAndExactHashes() {
        val proof = tk.glucodata.WearAdbPeerProof
        val endpoint = java.net.InetSocketAddress("192.168.10.8", 37373)
        assertEquals(endpoint, proof.decodeEndpoint(checkNotNull(proof.request(endpoint))))
        assertNull(proof.request(java.net.InetSocketAddress("127.0.0.1", 37373)))
        assertNull(proof.request(java.net.InetSocketAddress("8.8.8.8", 37373)))
        assertNull(proof.request(java.net.InetSocketAddress("192.168.10.8", 80)))
        assertNull(proof.decodeEndpoint(byteArrayOf(2, 0, 0, 1, 2, 3, 4)))
        assertNull(proof.decodePin(ByteArray(31)))
    }

    @Test fun bothTls13ConnectionsAuthenticateWithOneTemporaryIdentity() {
        val client = WirelessInstall.newIdentity()
        val trust = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("client", client.cert)
        }
        val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trust)
        }.trustManagers
        // Pairing and adbd have separate self-signed server certificates.
        repeat(2) {
            val server = WirelessInstall.newIdentity()
            val pass = CharArray(0)
            val keys = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("server", server.getPrivateKey("server"), pass, arrayOf(server.cert))
            }
            val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keys, pass)
            }.keyManagers
            val tls = SSLContext.getInstance("TLSv1.3").apply { init(keyManagers, trustManagers, null) }
            val host = InetAddress.getLoopbackAddress()
            ServerSocket(0, 1, host).use { listener ->
                listener.soTimeout = 5_000
                val result = FutureTask {
                    // Give the server an explicit peer address. Without it Conscrypt 2.5.2
                    // reflects on InetAddress.holder(), which JDK 21 disallows.
                    val raw = listener.accept()
                    (tls.socketFactory.createSocket(raw, host.hostAddress, raw.port, true) as SSLSocket).use { peer ->
                        peer.useClientMode = false
                        peer.needClientAuth = true
                        peer.soTimeout = 5_000
                        peer.startHandshake()
                        peer.outputStream.write(42)
                        peer.session.peerCertificates.single()
                    }
                }
                Thread(result).start()
                Socket(host, listener.localPort).use { raw ->
                    raw.soTimeout = 5_000
                    client.tls(raw).use { socket ->
                        assertEquals("TLSv1.3", socket.session.protocol)
                        assertEquals(42, socket.inputStream.read())
                        assertEquals(server.cert, socket.session.peerCertificates.single())
                    }
                }
                assertEquals(client.cert, result.get(5, TimeUnit.SECONDS))
            }
        }
        assertNotEquals(client.cert.publicKey, WirelessInstall.newIdentity().cert.publicKey)
    }
}
