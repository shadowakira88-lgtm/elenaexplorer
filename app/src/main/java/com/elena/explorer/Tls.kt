package com.elena.explorer

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Each phone owns a self-signed EC certificate. Peers pin its SHA-256 fingerprint (carried in the
 * pairing code), so there is no CA and no man-in-the-middle. The certificate is built by hand
 * (DER) to avoid pulling in BouncyCastle, which clashes with Android's built-in copy.
 */
object Tls {
    private val PASS = "elena-explorer".toCharArray()
    private var ks: KeyStore? = null

    @Volatile
    var fingerprint: String = ""
        private set

    @Synchronized
    fun init(ctx: Context) {
        if (ks != null) return
        val kf = File(ctx.filesDir, "key.pk8")
        val cf = File(ctx.filesDir, "cert.der")
        val (key, cert) = tryLoad(kf, cf) ?: generate(kf, cf)
        val k = KeyStore.getInstance(KeyStore.getDefaultType())
        k.load(null, null)
        k.setKeyEntry("elena", key, PASS, arrayOf<Certificate>(cert))
        ks = k
        fingerprint = sha256Hex(cert.encoded)
    }

    private fun tryLoad(kf: File, cf: File): Pair<PrivateKey, X509Certificate>? {
        return try {
            if (!kf.exists() || !cf.exists()) return null
            val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(kf.readBytes()))
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(cf.readBytes())) as X509Certificate
            cert.checkValidity()
            Pair(key, cert)
        } catch (e: Exception) {
            null
        }
    }

    private fun generate(kf: File, cf: File): Pair<PrivateKey, X509Certificate> {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val der = buildCert(kp)
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        kf.writeBytes(kp.private.encoded)
        cf.writeBytes(der)
        return Pair(kp.private, cert)
    }

    fun serverContext(): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks ?: throw IllegalStateException("TLS not initialised"), PASS)
        val c = SSLContext.getInstance("TLS")
        c.init(kmf.keyManagers, null, SecureRandom())
        return c
    }

    // ---- minimal DER ----

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val len = content.size
        val lb = when {
            len < 0x80 -> byteArrayOf(len.toByte())
            len < 0x100 -> byteArrayOf(0x81.toByte(), len.toByte())
            else -> byteArrayOf(0x82.toByte(), (len shr 8).toByte(), len.toByte())
        }
        return byteArrayOf(tag.toByte()) + lb + content
    }

    private fun cat(vararg p: ByteArray): ByteArray {
        var out = ByteArray(0)
        for (x in p) out += x
        return out
    }

    private fun seq(vararg p: ByteArray) = der(0x30, cat(*p))
    private fun set(vararg p: ByteArray) = der(0x31, cat(*p))

    private val OID_ECDSA_SHA256 = byteArrayOf(
        0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02,
    )
    private val OID_CN = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)

    private fun utcTime(d: Date): ByteArray {
        val f = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return der(0x17, f.format(d).toByteArray())
    }

    private fun buildCert(kp: KeyPair): ByteArray {
        val name = seq(set(seq(OID_CN, der(0x0C, "ElenaExplorer".toByteArray()))))
        val serialBytes = ByteArray(8)
        SecureRandom().nextBytes(serialBytes)
        serialBytes[0] = (serialBytes[0].toInt() and 0x7f or 0x40).toByte() // positive, non-zero lead
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 3600 * 1000)
        val notAfter = Date(now + 20L * 365 * 24 * 3600 * 1000)
        val algId = seq(OID_ECDSA_SHA256)
        val tbs = seq(
            der(0xA0, der(0x02, byteArrayOf(2))), // v3
            der(0x02, serialBytes),
            algId,
            name,
            seq(utcTime(notBefore), utcTime(notAfter)),
            name,
            kp.public.encoded, // SubjectPublicKeyInfo
        )
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(kp.private)
        sig.update(tbs)
        val sigBytes = sig.sign()
        return seq(tbs, algId, der(0x03, byteArrayOf(0) + sigBytes))
    }
}
