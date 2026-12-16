package app.paper15.core.net

import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.PSSParameterSpec
import java.util.Base64

/**
 * Signs Kalshi API requests: base64(sign(timestamp + METHOD + path)), where path is the
 * full URL path without the query. Kalshi keys are RSA (RSA-PSS, SHA-256, MGF1 SHA-256,
 * salt 32) or Ed25519; the PEM header does not say which, so the key itself is parsed.
 */
class KalshiSigner private constructor(
    val keyId: String,
    val kind: Kind,
    private val rsa: PrivateKey?,
    private val edSeed: ByteArray?,
) {
    enum class Kind(val label: String) { RSA("RSA"), ED25519("Ed25519") }

    fun sign(timestampMs: Long, method: String, path: String): String {
        val msg = (timestampMs.toString() + method.uppercase() + path.substringBefore('?')).toByteArray(Charsets.UTF_8)
        val sig = when (kind) {
            Kind.RSA -> rsaPss(rsa!!, msg)
            Kind.ED25519 -> Ed25519.sign(edSeed!!, msg)
        }
        return Base64.getEncoder().encodeToString(sig)
    }

    companion object {
        /** Throws [IllegalArgumentException] with a readable message for a bad key. */
        fun from(keyId: String, pem: String): KalshiSigner {
            require(keyId.isNotBlank()) { "Enter the API key ID" }
            val der = pemBody(pem)
            val isPkcs1 = pem.contains("BEGIN RSA PRIVATE KEY")
            if (isPkcs1) return KalshiSigner(keyId.trim(), Kind.RSA, rsaKey(wrapPkcs1(der)), null)
            return when {
                der.containsSeq(OID_ED25519) -> KalshiSigner(keyId.trim(), Kind.ED25519, null, edSeedFrom(der))
                der.containsSeq(OID_RSA) -> KalshiSigner(keyId.trim(), Kind.RSA, rsaKey(der), null)
                else -> throw IllegalArgumentException("Not an RSA or Ed25519 private key")
            }
        }

        private val OID_RSA = byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01)
        private val OID_ED25519 = byteArrayOf(0x06, 0x03, 0x2B, 0x65, 0x70)

        private fun pemBody(pem: String): ByteArray {
            val body = pem.lines().filterNot { it.startsWith("-----") }.joinToString("").filterNot { it.isWhitespace() }
            require(body.isNotEmpty()) { "Paste the private key, including the BEGIN and END lines" }
            return try {
                Base64.getDecoder().decode(body)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("The private key is not valid PEM text")
            }
        }

        private fun rsaKey(pkcs8: ByteArray): PrivateKey = try {
            KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        } catch (e: Exception) {
            throw IllegalArgumentException("Could not read the RSA key: ${e.message}")
        }

        /** PKCS#8 Ed25519: ... OCTET STRING { OCTET STRING (32-byte seed) }. */
        private fun edSeedFrom(der: ByteArray): ByteArray {
            for (i in 0 until der.size - 33) {
                if (der[i] == 0x04.toByte() && der[i + 1] == 0x20.toByte() && i + 34 <= der.size) {
                    if (i >= 2 && der[i - 2] == 0x04.toByte() && der[i - 1] == 0x22.toByte()) return der.copyOfRange(i + 2, i + 34)
                }
            }
            throw IllegalArgumentException("Could not read the Ed25519 key")
        }

        /** Wraps a PKCS#1 RSAPrivateKey in a PKCS#8 PrivateKeyInfo. */
        internal fun wrapPkcs1(pkcs1: ByteArray): ByteArray {
            val algId = byteArrayOf(0x30, 0x0D) + OID_RSA + byteArrayOf(0x05, 0x00)
            val version = byteArrayOf(0x02, 0x01, 0x00)
            val octet = byteArrayOf(0x04) + derLen(pkcs1.size) + pkcs1
            val inner = version + algId + octet
            return byteArrayOf(0x30) + derLen(inner.size) + inner
        }

        private fun derLen(n: Int): ByteArray = when {
            n < 0x80 -> byteArrayOf(n.toByte())
            n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
            n < 0x10000 -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
            else -> byteArrayOf(0x83.toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
        }

        private fun ByteArray.containsSeq(s: ByteArray): Boolean {
            outer@ for (i in 0..size - s.size) {
                for (j in s.indices) if (this[i + j] != s[j]) continue@outer
                return true
            }
            return false
        }

        private fun rsaPss(key: PrivateKey, msg: ByteArray): ByteArray {
            // Desktop Java names it RSASSA-PSS with explicit parameters; Android's
            // provider names the same scheme SHA256withRSA/PSS.
            val s = try {
                Signature.getInstance("RSASSA-PSS").apply {
                    setParameter(PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1))
                }
            } catch (_: Exception) {
                Signature.getInstance("SHA256withRSA/PSS")
            }
            s.initSign(key)
            s.update(msg)
            return s.sign()
        }
    }
}

/**
 * Ed25519 signing (RFC 8032), in plain BigInteger arithmetic so it works on every
 * Android version. Signing a request takes a few milliseconds, which is plenty.
 */
internal object Ed25519 {
    private val TWO: BigInteger = BigInteger.valueOf(2)
    private val P: BigInteger = TWO.pow(255) - BigInteger.valueOf(19)
    private val L: BigInteger = TWO.pow(252) + BigInteger("27742317777372353535851937790883648493")
    private val D: BigInteger = BigInteger.valueOf(-121665).mod(P) * BigInteger.valueOf(121666).modInverse(P) % P
    private val D2: BigInteger = D * TWO % P
    private val SQRT_M1: BigInteger = TWO.modPow((P - BigInteger.ONE) / BigInteger.valueOf(4), P)

    /** Extended coordinates (X, Y, Z, T) with x = X/Z, y = Y/Z, xy = T/Z. */
    private class Pt(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    private val B: Pt = run {
        val y = BigInteger.valueOf(4) * BigInteger.valueOf(5).modInverse(P) % P
        val x = recoverX(y, 0)
        Pt(x, y, BigInteger.ONE, x * y % P)
    }
    private val ZERO = Pt(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    private fun recoverX(y: BigInteger, sign: Int): BigInteger {
        val x2 = (y * y - BigInteger.ONE) * (D * y * y + BigInteger.ONE).modInverse(P) % P
        var x = x2.modPow((P + BigInteger.valueOf(3)) / BigInteger.valueOf(8), P)
        if ((x * x - x2).mod(P) != BigInteger.ZERO) x = x * SQRT_M1 % P
        if (x.testBit(0) != (sign == 1)) x = P - x
        return x.mod(P)
    }

    private fun add(a: Pt, b: Pt): Pt {
        val aa = (a.y - a.x) * (b.y - b.x) % P
        val bb = (a.y + a.x) * (b.y + b.x) % P
        val c = a.t * D2 % P * b.t % P
        val d = a.z * TWO * b.z % P
        val e = bb - aa
        val f = d - c
        val g = d + c
        val h = bb + aa
        return Pt((e * f).mod(P), (g * h).mod(P), (f * g).mod(P), (e * h).mod(P))
    }

    private fun mul(s: BigInteger, p: Pt): Pt {
        var q = ZERO
        var r = p
        var k = s
        while (k.signum() > 0) {
            if (k.testBit(0)) q = add(q, r)
            r = add(r, r)
            k = k.shiftRight(1)
        }
        return q
    }

    private fun encode(p: Pt): ByteArray {
        val zi = p.z.modInverse(P)
        val x = p.x * zi % P
        val y = p.y * zi % P
        val out = le(y, 32)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    private fun le(n: BigInteger, len: Int): ByteArray {
        val be = n.toByteArray()
        val out = ByteArray(len)
        for (i in be.indices) {
            val j = be.size - 1 - i
            if (i < len) out[i] = be[j]
        }
        return out
    }

    private fun fromLe(b: ByteArray): BigInteger = BigInteger(1, b.reversedArray())

    private fun sha512(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        parts.forEach(md::update)
        return md.digest()
    }

    fun publicKey(seed: ByteArray): ByteArray = encode(mul(scalar(seed), B))

    private fun scalar(seed: ByteArray): BigInteger {
        val h = sha512(seed).copyOfRange(0, 32)
        h[0] = (h[0].toInt() and 248).toByte()
        h[31] = (h[31].toInt() and 127 or 64).toByte()
        return fromLe(h)
    }

    fun sign(seed: ByteArray, msg: ByteArray): ByteArray {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
        val h = sha512(seed)
        val a = scalar(seed)
        val pub = encode(mul(a, B))
        val r = fromLe(sha512(h.copyOfRange(32, 64), msg)).mod(L)
        val rEnc = encode(mul(r, B))
        val k = fromLe(sha512(rEnc, pub, msg)).mod(L)
        val s = (r + k * a).mod(L)
        return rEnc + le(s, 32)
    }
}
