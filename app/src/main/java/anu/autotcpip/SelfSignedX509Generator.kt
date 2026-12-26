package anu.autotcpip

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Pure-Kotlin RFC 5280 X.509 v3 self-signed RSA certificate generator using
 * standard DER encoding with Android's built-in Signature and CertificateFactory.
 */
object SelfSignedX509Generator {

    // OID 1.2.840.113549.1.1.11 (sha256WithRSAEncryption)
    private val OID_SHA256_WITH_RSA = byteArrayOf(
        0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B
    )

    // OID 2.5.4.3 (id-at-commonName)
    private val OID_COMMON_NAME = byteArrayOf(0x55, 0x04, 0x03)

    private val UTC_TIME_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'", Locale.US).withZone(ZoneOffset.UTC)
    private val GENERALIZED_TIME_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'", Locale.US).withZone(ZoneOffset.UTC)

    fun generate(
        keyPair: KeyPair,
        commonName: String = "Auto TCP/IP 5555",
        validityYears: Long = 25L
    ): X509Certificate {
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val notBefore = now.minus(1, ChronoUnit.DAYS)
        val notAfter = now.plus(validityYears * 365L, ChronoUnit.DAYS)

        var serial = BigInteger(63, SecureRandom())
        if (serial.signum() <= 0) {
            serial = BigInteger.ONE
        }

        val sigAlg = derSequence(derOid(OID_SHA256_WITH_RSA), derNull())
        val name = derSequence(
            derSet(
                derSequence(
                    derOid(OID_COMMON_NAME),
                    derUtf8String(commonName.ifBlank { "Auto TCP/IP 5555" })
                )
            )
        )
        val validity = derSequence(derTime(notBefore), derTime(notAfter))
        val spki = keyPair.public.encoded

        val tbsCertificate = derSequence(
            derExplicit(0, derInteger(BigInteger.valueOf(2))), // X.509 v3
            derInteger(serial),
            sigAlg,
            name,
            validity,
            name,
            spki
        )

        val signatureBytes = Signature.getInstance("SHA256withRSA").run {
            initSign(keyPair.private)
            update(tbsCertificate)
            sign()
        }

        val certDer = derSequence(
            tbsCertificate,
            sigAlg,
            derBitString(signatureBytes)
        )

        val factory = CertificateFactory.getInstance("X.509")
        return factory.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    private fun derLength(len: Int): ByteArray {
        require(len >= 0) { "DER length must be non-negative: $len" }
        if (len < 0x80) return byteArrayOf(len.toByte())
        var count = 0
        var v = len
        while (v > 0) {
            count++
            v = v ushr 8
        }
        val out = ByteArray(1 + count)
        out[0] = (0x80 or count).toByte()
        v = len
        for (i in count downTo 1) {
            out[i] = (v and 0xFF).toByte()
            v = v ushr 8
        }
        return out
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val lenBytes = derLength(content.size)
        val out = ByteArray(1 + lenBytes.size + content.size)
        out[0] = tag.toByte()
        System.arraycopy(lenBytes, 0, out, 1, lenBytes.size)
        System.arraycopy(content, 0, out, 1 + lenBytes.size, content.size)
        return out
    }

    private fun derInteger(value: BigInteger): ByteArray = derTlv(0x02, value.toByteArray())

    private fun derBitString(data: ByteArray): ByteArray {
        val prefixed = ByteArray(data.size + 1)
        prefixed[0] = 0x00
        System.arraycopy(data, 0, prefixed, 1, data.size)
        return derTlv(0x03, prefixed)
    }

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derOid(encodedOid: ByteArray): ByteArray = derTlv(0x06, encodedOid)

    private fun derUtf8String(value: String): ByteArray =
        derTlv(0x0C, value.toByteArray(Charsets.UTF_8))

    private fun derTime(instant: Instant): ByteArray {
        val year = instant.atZone(ZoneOffset.UTC).year
        return if (year in 1950..2049) {
            derTlv(0x17, UTC_TIME_FMT.format(instant).toByteArray(Charsets.US_ASCII))
        } else {
            derTlv(0x18, GENERALIZED_TIME_FMT.format(instant).toByteArray(Charsets.US_ASCII))
        }
    }

    private fun derSequence(vararg items: ByteArray): ByteArray = derContainer(0x30, items)

    private fun derSet(vararg items: ByteArray): ByteArray = derContainer(0x31, items)

    private fun derExplicit(tagNumber: Int, content: ByteArray): ByteArray =
        derTlv(0xA0 or tagNumber, content)

    private fun derContainer(tag: Int, items: Array<out ByteArray>): ByteArray {
        var total = 0
        for (item in items) total += item.size
        val body = ByteArray(total)
        var offset = 0
        for (item in items) {
            System.arraycopy(item, 0, body, offset, item.size)
            offset += item.size
        }
        return derTlv(tag, body)
    }
}
