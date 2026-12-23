package ai.antigem.license

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Pure-Kotlin RFC 8032 Ed25519 signature verifier.
 * Works on all Android API levels (minSdk 24+) without java.security Ed25519 support.
 */
internal object Ed25519Verifier {
    private val Q = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L = BigInteger.ONE.shiftLeft(252).add(
        BigInteger("27742317777372353535851937790883648493")
    )
    private val D = BigInteger("-121665").multiply(
        BigInteger("121666").modInverse(Q)
    ).mod(Q)
    private val D2 = D.shiftLeft(1).mod(Q)
    private val I = BigInteger.valueOf(2).modPow(Q.subtract(BigInteger.ONE).shiftRight(2), Q)

    private val BX: BigInteger
    private val BY = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(Q)).mod(Q)
    private val B: ExtPoint

    init {
        BX = xRecover(BY, 0)
        B = ExtPoint(BX, BY, BigInteger.ONE, BX.multiply(BY).mod(Q))
    }

    private data class ExtPoint(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger
    )

    private val IDENTITY = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    fun verify(message: ByteArray, signature: ByteArray, publicKey: ByteArray): Boolean {
        if (signature.size != 64 || publicKey.size != 32) return false
        return try {
            val aPoint = decodePoint(publicKey) ?: return false
            val rBytes = signature.copyOfRange(0, 32)
            val rPoint = decodePoint(rBytes) ?: return false
            val s = decodeLittleEndian(signature.copyOfRange(32, 64))
            if (s >= L) return false

            val hDigest = sha512(rBytes + publicKey + message)
            val h = decodeLittleEndian(hDigest).mod(L)

            val lhs = scalarMult(B, s)
            val rhs = add(rPoint, scalarMult(aPoint, h))
            pointsEqual(lhs, rhs)
        } catch (_: Exception) {
            false
        }
    }

    private fun sha512(input: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-512").digest(input)

    private fun decodeLittleEndian(bytes: ByteArray): BigInteger {
        val reversed = bytes.reversedArray()
        return BigInteger(1, reversed)
    }

    private fun decodePoint(enc: ByteArray): ExtPoint? {
        val copy = enc.copyOf()
        val xSign = (copy[31].toInt() ushr 7) and 1
        copy[31] = (copy[31].toInt() and 0x7F).toByte()
        val y = decodeLittleEndian(copy)
        if (y >= Q) return null
        val x = xRecover(y, xSign)
        // Verify point is on curve: -x^2 + y^2 == 1 + D * x^2 * y^2 (mod Q)
        val x2 = x.multiply(x).mod(Q)
        val y2 = y.multiply(y).mod(Q)
        val lhs = y2.subtract(x2).mod(Q)
        val rhs = BigInteger.ONE.add(D.multiply(x2).mod(Q).multiply(y2)).mod(Q)
        if (lhs != rhs) return null
        return ExtPoint(x, y, BigInteger.ONE, x.multiply(y).mod(Q))
    }

    private fun xRecover(y: BigInteger, expectedSign: Int): BigInteger {
        val y2 = y.multiply(y).mod(Q)
        val u = y2.subtract(BigInteger.ONE).mod(Q)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(Q)
        val xx = u.multiply(v.modInverse(Q)).mod(Q)
        var x = xx.modPow(Q.add(BigInteger.valueOf(3)).shiftRight(3), Q)
        if (x.multiply(x).subtract(xx).mod(Q) != BigInteger.ZERO) {
            x = x.multiply(I).mod(Q)
        }
        if (x.testBit(0) != (expectedSign == 1)) {
            x = Q.subtract(x).mod(Q)
        }
        return x
    }

    private fun add(p: ExtPoint, q: ExtPoint): ExtPoint {
        val a = p.y.subtract(p.x).multiply(q.y.subtract(q.x)).mod(Q)
        val b = p.y.add(p.x).multiply(q.y.add(q.x)).mod(Q)
        val c = p.t.multiply(D2).multiply(q.t).mod(Q)
        val d = p.z.shiftLeft(1).multiply(q.z).mod(Q)
        val e = b.subtract(a).mod(Q)
        val f = d.subtract(c).mod(Q)
        val g = d.add(c).mod(Q)
        val h = b.add(a).mod(Q)
        return ExtPoint(
            x = e.multiply(f).mod(Q),
            y = g.multiply(h).mod(Q),
            z = f.multiply(g).mod(Q),
            t = e.multiply(h).mod(Q)
        )
    }

    private fun doublePoint(p: ExtPoint): ExtPoint {
        val a = p.x.multiply(p.x).mod(Q)
        val b = p.y.multiply(p.y).mod(Q)
        val c = p.z.multiply(p.z).shiftLeft(1).mod(Q)
        val d = Q.subtract(a).mod(Q)
        val e = p.x.add(p.y).pow(2).subtract(a).subtract(b).mod(Q)
        val g = d.add(b).mod(Q)
        val f = g.subtract(c).mod(Q)
        val h = d.subtract(b).mod(Q)
        return ExtPoint(
            x = e.multiply(f).mod(Q),
            y = g.multiply(h).mod(Q),
            z = f.multiply(g).mod(Q),
            t = e.multiply(h).mod(Q)
        )
    }

    private fun scalarMult(p: ExtPoint, scalar: BigInteger): ExtPoint {
        var res = IDENTITY
        var acc = p
        for (i in 0 until scalar.bitLength()) {
            if (scalar.testBit(i)) {
                res = add(res, acc)
            }
            acc = doublePoint(acc)
        }
        return res
    }

    private fun pointsEqual(p: ExtPoint, q: ExtPoint): Boolean {
        val xEq = p.x.multiply(q.z).subtract(q.x.multiply(p.z)).mod(Q) == BigInteger.ZERO
        val yEq = p.y.multiply(q.z).subtract(q.y.multiply(p.z)).mod(Q) == BigInteger.ZERO
        return xEq && yEq
    }
}
