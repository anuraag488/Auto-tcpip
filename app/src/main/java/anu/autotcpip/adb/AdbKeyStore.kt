package anu.autotcpip.adb

import android.content.Context
import android.util.Log
import anu.autotcpip.SelfSignedX509Generator
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec

internal data class AdbKeyMaterial(
    val privateKey: PrivateKey,
    val certificate: Certificate
)

internal object AdbKeyStore {

    private const val TAG = "AdbKeyStore"
    const val KEY_FILE_NAME = "adb_private.key"
    const val CERT_FILE_NAME = "adb_cert.der"
    const val DEVICE_NAME = "AutoTcpipApp"

    fun hasSavedKeys(context: Context): Boolean {
        return File(context.filesDir, KEY_FILE_NAME).exists() &&
            File(context.filesDir, CERT_FILE_NAME).exists()
    }

    fun loadOrCreate(context: Context): AdbKeyMaterial {
        val keyFile = File(context.filesDir, KEY_FILE_NAME)
        val certFile = File(context.filesDir, CERT_FILE_NAME)

        val loadedPair = if (keyFile.exists() && certFile.exists()) {
            runCatching {
                val keySpec = PKCS8EncodedKeySpec(keyFile.readBytes())
                val loadedKey = KeyFactory.getInstance("RSA").generatePrivate(keySpec)
                val loadedCert = certFile.inputStream().use { input ->
                    CertificateFactory.getInstance("X.509").generateCertificate(input)
                }
                AdbKeyMaterial(loadedKey, loadedCert)
            }.onFailure { err ->
                Log.w(TAG, "Corrupt ADB key/cert on disk; regenerating: ${err.message}")
                runCatching { keyFile.delete() }
                runCatching { certFile.delete() }
            }.getOrNull()
        } else {
            null
        }

        if (loadedPair != null) {
            return loadedPair
        }

        val keyPair = KeyPairGenerator.getInstance("RSA").apply {
            initialize(2048, SecureRandom())
        }.generateKeyPair()

        val privateKey = keyPair.private
        val certificate = generateSelfSignedCert(keyPair.public, keyPair.private)

        writeBytesAtomically(keyFile, privateKey.encoded)
        writeBytesAtomically(certFile, certificate.encoded)
        return AdbKeyMaterial(privateKey, certificate)
    }

    private fun writeBytesAtomically(target: File, data: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(data)
        if (!tmp.renameTo(target)) {
            target.writeBytes(data)
            runCatching { tmp.delete() }
        }
    }

    private fun generateSelfSignedCert(publicKey: PublicKey, privateKey: PrivateKey): Certificate {
        return SelfSignedX509Generator.generate(
            keyPair = KeyPair(publicKey, privateKey),
            commonName = DEVICE_NAME
        )
    }
}
