package com.sunnytv.app.install

import android.content.Context
import android.os.Build
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateExtensions
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.KeyIdentifier
import android.sun.security.x509.PrivateKeyUsageExtension
import android.sun.security.x509.SubjectKeyIdentifierExtension
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.android.AdbMdns
import java.io.File
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Talks to this phone's own adbd over Wireless debugging, like Shizuku or LADB, so
 * SunnyTV can run one shell command: starting the system installer as the shell user.
 * Uses libadb-android (Apache-2.0), github.com/MuntashirAkon/libadb-android.
 */
class Adb private constructor(ctx: Context) : AbsAdbConnectionManager() {
    private val key: PrivateKey
    private val cert: Certificate

    init {
        api = Build.VERSION.SDK_INT
        val keyFile = File(ctx.filesDir, "adb.key")
        val certFile = File(ctx.filesDir, "adb.crt")
        if (keyFile.exists() && certFile.exists()) {
            key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            cert = certFile.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
        } else {
            val gen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }
            val pair = gen.generateKeyPair()
            key = pair.private
            cert = selfSigned(pair.public, pair.private)
            keyFile.writeBytes(key.encoded)
            certFile.writeBytes(cert.encoded)
        }
    }

    override fun getPrivateKey() = key
    override fun getCertificate() = cert
    override fun getDeviceName() = "SunnyTV"

    private fun selfSigned(pub: java.security.PublicKey, priv: PrivateKey): Certificate {
        val alg = "SHA512withRSA"
        val name = X500Name("CN=SunnyTV")
        val from = Date()
        val to = Date(from.time + 10L * 365 * 24 * 3600 * 1000)
        val ext = CertificateExtensions().apply {
            set("SubjectKeyIdentifier", SubjectKeyIdentifierExtension(KeyIdentifier(pub).identifier))
            set("PrivateKeyUsage", PrivateKeyUsageExtension(from, to))
        }
        val info = X509CertInfo().apply {
            set("version", CertificateVersion(2))
            set("serialNumber", CertificateSerialNumber(Random().nextInt() and Int.MAX_VALUE))
            set("algorithmID", CertificateAlgorithmId(AlgorithmId.get(alg)))
            set("subject", CertificateSubjectName(name))
            set("key", CertificateX509Key(pub))
            set("validity", CertificateValidity(from, to))
            set("issuer", CertificateIssuerName(name))
            set("extensions", ext)
        }
        return X509CertImpl(info).apply { sign(priv, alg) }
    }

    companion object {
        @Volatile private var instance: Adb? = null
        fun get(ctx: Context): Adb = instance ?: synchronized(this) {
            instance ?: Adb(ctx.applicationContext).also { instance = it }
        }

        /** Finds the pairing port that the "Pair with code" dialog opens. Blocking. */
        fun findPairingPort(ctx: Context, timeoutMs: Long): Pair<String, Int>? {
            val found = AtomicReference<Pair<String, Int>?>(null)
            val latch = CountDownLatch(1)
            val mdns = AdbMdns(ctx, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { host: InetAddress?, port: Int ->
                if (host != null && port > 0) { found.set(host.hostAddress!! to port); latch.countDown() }
            }
            mdns.start()
            try { latch.await(timeoutMs, TimeUnit.MILLISECONDS) } finally { mdns.stop() }
            return found.get()
        }

        /** Pairs with the code shown in Wireless debugging. Blocking. */
        fun pair(ctx: Context, code: String): Boolean {
            val (host, port) = findPairingPort(ctx, 15_000) ?: return false
            return runCatching { get(ctx).pair(host, port, code.trim()) }.getOrDefault(false)
        }

        /** Why the last [shell] call failed, for the error report and the on-screen message. */
        @Volatile var lastError: String? = null
            private set

        /**
         * Connects (Wireless debugging must be on) and runs one shell command. Blocking.
         * A connection left over from earlier goes stale when Wireless debugging restarts
         * or the network changes, so a failed try reconnects from scratch once.
         */
        @Synchronized
        fun shell(ctx: Context, command: String): String? {
            for (attempt in 0..1) {
                val result = runCatching {
                    val adb = get(ctx)
                    if (attempt > 0 || !adb.isConnected) {
                        runCatching { adb.disconnect() }
                        check(adb.autoConnect(ctx.applicationContext, 10_000)) { "couldn't find Wireless debugging on this network" }
                    }
                    adb.openStream("shell:$command").use { s ->
                        s.openInputStream().use { it.readBytes().toString(Charsets.UTF_8) }
                    }
                }
                result.onSuccess { lastError = null; return it }
                lastError = result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
            }
            com.sunnytv.app.CrashLog.note(ctx, "Wireless debugging: $lastError")
            return null
        }
    }
}
