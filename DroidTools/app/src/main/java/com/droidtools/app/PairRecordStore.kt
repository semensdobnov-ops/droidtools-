package com.droidtools.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.pkcs.RSAPublicKey as BcRsaPublicKey
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.RSAPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Date
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Creates and securely persists the host identity used by the Lockdown Pair request.
 * Private keys are encrypted with an AES-GCM key held by Android Keystore.
 */
internal object PairRecordStore {
    data class Prepared(
        val deviceKeyFingerprint: String,
        val hostId: String,
        val systemBuid: String,
        val pairRecordXml: String,
        // Ephemeral TLS material; the stored PairRecord remains AES-GCM encrypted.
        // This value is written only to a short-lived app-private file for the root helper.
        val tlsCredentialsPem: String,
        val reusedExistingRecord: Boolean = false
    )

    private const val PREFS = "droidtools_pairing_v1"
    private const val ENCRYPTED_RECORD = "encrypted_record"
    private const val ENCRYPTED_RECORD_PREFIX = "encrypted_record_"
    private const val SYSTEM_BUID_KEY = "system_buid"
    private const val HOST_ID_KEY = "host_id"
    private const val KEY_ALIAS = "DroidTools.PairRecord.AES.v1"
    // Use this provider instance directly. Android may already register a
    // restricted provider named "BC"; looking it up by name can select that
    // provider instead of the bundled Bouncy Castle implementation.
    private val cryptoProvider = BouncyCastleProvider()

    @Synchronized
    fun prepare(context: Context, devicePublicKeyBase64: String): Prepared {
        val cleanKey = devicePublicKeyBase64.filterNot { it.isWhitespace() }
        require(cleanKey.isNotEmpty()) { "iPhone не передал DevicePublicKey" }

        // Lockdown implementations may return DevicePublicKey as base64 of a PEM
        // document, not directly as DER SubjectPublicKeyInfo. Accept both PEM and
        // DER, and both PKCS#1 RSAPublicKey and X.509 SubjectPublicKeyInfo forms.
        val suppliedBytes = Base64.decode(cleanKey, Base64.DEFAULT)
        val suppliedText = suppliedBytes.toString(Charsets.US_ASCII).trim()
        val deviceKeyDer = if (suppliedText.startsWith("-----BEGIN")) {
            val pemBody = suppliedText.lineSequence()
                .filterNot { it.trim().startsWith("-----") }
                .joinToString("") { it.trim() }
            require(pemBody.isNotEmpty()) { "DevicePublicKey PEM не содержит данных" }
            Base64.decode(pemBody, Base64.DEFAULT)
        } else {
            suppliedBytes
        }
        require(deviceKeyDer.isNotEmpty()) { "Пустой DER-ключ iPhone" }

        val devicePublicKey = parseRsaPublicKey(deviceKeyDer)
        val fingerprint = sha256(deviceKeyDer)

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Keep one encrypted PairRecord per physical Apple device. The legacy
        // single-record key remains a migration fallback and points to the
        // most recently prepared device for older callers of loadExisting().
        val deviceRecordKey = ENCRYPTED_RECORD_PREFIX + fingerprint
        val storedForDevice = prefs.getString(deviceRecordKey, null)
        val storedLegacy = prefs.getString(ENCRYPTED_RECORD, null)
        val stored = storedForDevice ?: storedLegacy
        val previous = stored?.let { decryptRecord(it) }
            ?.takeIf {
                it.deviceKeyFingerprint == fingerprint &&
                    hostCertificateSupportsTlsClientSignature(it.hostCertificate)
            }

        // SystemBUID identifies this host installation, so all paired devices
        // must share it. Migrate an existing record's BUID instead of changing it.
        val stableSystemBuid = prefs.getString(SYSTEM_BUID_KEY, null)
            ?: previous?.systemBuid
            ?: UUID.randomUUID().toString().uppercase()
        val stableHostId = prefs.getString(HOST_ID_KEY, null)
            ?: previous?.hostId
            ?: UUID.randomUUID().toString().uppercase()
        check(prefs.edit()
            .putString(SYSTEM_BUID_KEY, stableSystemBuid)
            .putString(HOST_ID_KEY, stableHostId)
            .commit()) {
            "Не удалось сохранить HostID/SystemBUID"
        }

        val record = previous?.copy(systemBuid = stableSystemBuid, hostId = stableHostId)
            ?: createRecord(devicePublicKey, fingerprint, stableSystemBuid, stableHostId)
        if (previous == null || previous.systemBuid != stableSystemBuid ||
            previous.hostId != stableHostId || storedForDevice == null
        ) {
            val encryptedRecord = encryptRecord(record)
            check(prefs.edit()
                .putString(deviceRecordKey, encryptedRecord)
                .putString(ENCRYPTED_RECORD, encryptedRecord)
                .commit()) {
                "Не удалось сохранить PairRecord в Android Keystore"
            }
        } else if (storedForDevice != null && storedLegacy != storedForDevice) {
            // Keep the legacy pointer synchronized without replacing any
            // other device-specific record.
            check(prefs.edit().putString(ENCRYPTED_RECORD, storedForDevice).commit()) {
                "Не удалось обновить активную ссылку PairRecord"
            }
        }

        return Prepared(
            deviceKeyFingerprint = fingerprint,
            hostId = record.hostId,
            systemBuid = record.systemBuid,
            pairRecordXml = record.toPairRecordXml(),
            tlsCredentialsPem = record.toTlsCredentialsPem(),
            reusedExistingRecord = previous != null
        )
    }

    /**
     * Lockdown TLS authenticates the host with HostCertificate and
     * HostPrivateKey. RootCertificate is the issuer/CA, not the TLS client
     * identity. Reject legacy records whose host certificate cannot be used
     * for TLS client authentication, then regenerate them with the same
     * HostID/SystemBUID.
     */
    private fun hostCertificateSupportsTlsClientSignature(encoded: ByteArray): Boolean = try {
        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(encoded)) as X509Certificate
        val keyUsage = certificate.keyUsage
        val extendedKeyUsage = certificate.extendedKeyUsage
        // HostCertificate is an end-entity certificate (CA:FALSE). The
        // previous check used >= 0, which only accepts CA certificates and
        // therefore rejected every HostCertificate generated below.
        certificate.basicConstraints < 0 &&
            (keyUsage == null || (keyUsage.isNotEmpty() && keyUsage[0])) &&
            (extendedKeyUsage == null || extendedKeyUsage.contains("1.3.6.1.5.5.7.3.2"))
    } catch (_: Exception) {
        false
    }

    private fun parseRsaPublicKey(der: ByteArray): PublicKey {
        // Force Bouncy Castle: Android's platform RSA KeyFactory may route
        // imported public-key specs to AndroidKeyStore and reject them.
        val factory = KeyFactory.getInstance("RSA", cryptoProvider)
        try {
            return factory.generatePublic(X509EncodedKeySpec(der))
        } catch (_: Exception) {
            // Apple DevicePublicKey is commonly PKCS#1 RSAPublicKey DER.
            // Android's X509EncodedKeySpec expects the outer SubjectPublicKeyInfo
            // wrapper, so convert the raw modulus/exponent explicitly.
        }

        val primitive = ASN1Primitive.fromByteArray(der)
        val rsa = try {
            BcRsaPublicKey.getInstance(primitive)
        } catch (_: Exception) {
            val subjectPublicKeyInfo = SubjectPublicKeyInfo.getInstance(primitive)
            BcRsaPublicKey.getInstance(subjectPublicKeyInfo.parsePublicKey())
        }
        return factory.generatePublic(
            RSAPublicKeySpec(rsa.modulus, rsa.publicExponent)
        )
    }

    private data class StoredRecord(
        val deviceKeyFingerprint: String,
        val hostId: String,
        val systemBuid: String,
        val rootPrivateKey: ByteArray,
        val hostPrivateKey: ByteArray,
        val rootCertificate: ByteArray,
        val hostCertificate: ByteArray,
        val deviceCertificate: ByteArray
    ) {
        fun toTlsCredentialsPem(): String {
            fun pem(label: String, value: ByteArray): String {
                val body = Base64.encodeToString(value, Base64.NO_WRAP)
                    .chunked(64).joinToString("\n")
                return "-----BEGIN $label-----\n$body\n-----END $label-----\n"
            }
            // Match libimobiledevice's Lockdown TLS implementation: it loads
            // RootCertificate and RootPrivateKey as the TLS client identity.
            // HostCertificate is included in the PairRecord for pairing, but is
            // not the credential pair used for this TLS transition.
            return pem("CERTIFICATE", rootCertificate) +
                pem("PRIVATE KEY", rootPrivateKey)
        }

        fun toPairRecordXml(): String {
            fun pem(value: ByteArray): ByteArray {
                val encoded = Base64.encodeToString(value, Base64.NO_WRAP)
                val body = encoded.chunked(64).joinToString("\n")
                return "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n"
                    .toByteArray(Charsets.US_ASCII)
            }
            fun data(name: String, value: ByteArray) =
                "<key>$name</key><data>${Base64.encodeToString(value, Base64.NO_WRAP)}</data>"

            // Private keys remain inside the AES-GCM encrypted local PairRecord.
            // Apple's Lockdown Pair request includes the certificates and host
            // identifiers but strips HostPrivateKey and RootPrivateKey.
            return "<dict>" +
                data("DeviceCertificate", pem(deviceCertificate)) +
                data("HostCertificate", pem(hostCertificate)) +
                "<key>HostID</key><string>$hostId</string>" +
                data("RootCertificate", pem(rootCertificate)) +
                "<key>SystemBUID</key><string>$systemBuid</string>" +
                "</dict>"
        }
    }

    private fun createRecord(devicePublicKey: PublicKey, fingerprint: String, systemBuid: String, hostId: String): StoredRecord {
        val generator = KeyPairGenerator.getInstance("RSA", cryptoProvider)
        generator.initialize(2048, SecureRandom())
        val rootPair = generator.generateKeyPair()
        val hostPair = generator.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 60L * 60L * 1000L)
        val notAfter = Date(now + 10L * 365L * 24L * 60L * 60L * 1000L)
        val rootName = X500Name("CN=DroidTools Pairing Root")
        val hostName = X500Name("CN=DroidTools Host")
        val deviceName = X500Name("CN=Apple Device")

        val extensionUtils = JcaX509ExtensionUtils()

        fun certificate(
            issuer: X500Name,
            subject: X500Name,
            publicKey: PublicKey,
            signingKey: java.security.PrivateKey,
            serial: BigInteger,
            isCa: Boolean,
            keyUsage: Int,
            includeSubjectKeyId: Boolean
        ): X509Certificate {
            val builder = JcaX509v3CertificateBuilder(
                issuer, serial, notBefore, notAfter, subject, publicKey
            )
            builder.addExtension(Extension.basicConstraints, true, BasicConstraints(isCa))
            builder.addExtension(Extension.keyUsage, true, KeyUsage(keyUsage))
            if (includeSubjectKeyId) {
                builder.addExtension(
                    Extension.subjectKeyIdentifier,
                    false,
                    extensionUtils.createSubjectKeyIdentifier(publicKey)
                )
            }
            val signer = JcaContentSignerBuilder("SHA256withRSA")
                .setProvider(cryptoProvider).build(signingKey)
            return JcaX509CertificateConverter().setProvider(cryptoProvider)
                .getCertificate(builder.build(signer))
        }

        val rootCert = certificate(
            rootName, rootName, rootPair.public, rootPair.private, BigInteger("1"),
            true, KeyUsage.digitalSignature or KeyUsage.keyCertSign or KeyUsage.cRLSign, true
        )
        val hostCert = certificate(
            rootName, hostName, hostPair.public, rootPair.private, BigInteger("2"),
            false, KeyUsage.digitalSignature or KeyUsage.keyEncipherment, true
        )
        val deviceCert = certificate(
            rootName, deviceName, devicePublicKey, rootPair.private, BigInteger("3"),
            false, KeyUsage.digitalSignature or KeyUsage.keyEncipherment, true
        )

        return StoredRecord(
            deviceKeyFingerprint = fingerprint,
            hostId = hostId,
            systemBuid = systemBuid,
            rootPrivateKey = rootPair.private.encoded,
            hostPrivateKey = hostPair.private.encoded,
            rootCertificate = rootCert.encoded,
            hostCertificate = hostCert.encoded,
            deviceCertificate = deviceCert.encoded
        )
    }

    private fun encode(record: StoredRecord): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeUTF(record.deviceKeyFingerprint)
            out.writeUTF(record.hostId)
            out.writeUTF(record.systemBuid)
            listOf(record.rootPrivateKey, record.hostPrivateKey, record.rootCertificate,
                record.hostCertificate, record.deviceCertificate).forEach {
                out.writeInt(it.size)
                out.write(it)
            }
        }
        return bytes.toByteArray()
    }

    private fun decode(bytes: ByteArray): StoredRecord {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            fun readBytes(): ByteArray {
                val size = input.readInt()
                require(size in 1..65536) { "Некорректный размер PairRecord" }
                return ByteArray(size).also(input::readFully)
            }
            return StoredRecord(
                input.readUTF(), input.readUTF(), input.readUTF(),
                readBytes(), readBytes(), readBytes(), readBytes(), readBytes()
            )
        }
    }

    @Synchronized
    fun loadExisting(context: Context): Prepared? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val encrypted = prefs.getString(ENCRYPTED_RECORD, null) ?: return null
        val record = decryptRecord(encrypted) ?: return null
        return Prepared(
            deviceKeyFingerprint = record.deviceKeyFingerprint,
            hostId = record.hostId,
            systemBuid = record.systemBuid,
            pairRecordXml = record.toPairRecordXml(),
            tlsCredentialsPem = record.toTlsCredentialsPem(),
            reusedExistingRecord = true
        )
    }

    private fun encryptRecord(record: StoredRecord): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateAesKey())
        val encrypted = cipher.doFinal(encode(record))
        val combined = cipher.iv + encrypted
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decryptRecord(value: String): StoredRecord? = try {
        val combined = Base64.decode(value, Base64.DEFAULT)
        require(combined.size > 12)
        val iv = combined.copyOfRange(0, 12)
        val encrypted = combined.copyOfRange(12, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateAesKey(), GCMParameterSpec(128, iv))
        decode(cipher.doFinal(encrypted))
    } catch (_: Exception) {
        null
    }

    private fun getOrCreateAesKey(): SecretKey {
        val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
