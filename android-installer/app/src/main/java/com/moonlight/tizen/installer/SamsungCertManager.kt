package com.moonlight.tizen.installer

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.ExtensionsGenerator
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.openssl.jcajce.JcaPEMWriter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringWriter
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Security
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.zip.ZipInputStream

data class SamsungCertBundle(
    val duid: String,
    val authorP12: ByteArray,
    val distributorP12: ByteArray,
    val password: String
)

class SamsungCertManager(private val context: Context) {
    companion object {
        private const val EXTENSION_INFO_URL =
            "https://download.tizen.org/sdk/tizenstudio/official/extension_info.xml"
        private const val FALLBACK_EXTENSION_URL =
            "https://download.tizen.org/sdk/extensions/tizen-certificate-extension_2.0.70.zip"
        private const val AUTHOR_CA_NAME = "vd_tizen_dev_author_ca.cer"
        private const val PARTNER_CA_NAME = "vd_tizen_dev_partner2.crt"
        private const val PUBLIC_CA_NAME = "vd_tizen_dev_public2.crt"

        init {
            if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
                Security.addProvider(BouncyCastleProvider())
            }
        }
    }

    private val caDir = File(context.filesDir, "samsung-ca")
    private val certDir = File(context.filesDir, "samsung-certs")

    private fun certFileForDuid(duid: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(duid.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(certDir, "duid-$hash.json")
    }

    fun loadSavedCert(duid: String): SamsungCertBundle? {
        val file = certFileForDuid(duid)
        if (!file.exists()) return null
        return try {
            val json = JSONObject(file.readText())
            val authorB64 = json.optString("authorP12")
            val distB64 = json.optString("distributorP12")
            val password = json.optString("password")
            if (authorB64.isBlank() || distB64.isBlank() || password.isBlank()) return null
            SamsungCertBundle(
                duid = duid,
                authorP12 = Base64.getDecoder().decode(authorB64),
                distributorP12 = Base64.getDecoder().decode(distB64),
                password = password
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun saveCert(bundle: SamsungCertBundle) {
        certDir.mkdirs()
        val json = JSONObject().apply {
            put("duid", bundle.duid)
            put("authorP12", Base64.getEncoder().encodeToString(bundle.authorP12))
            put("distributorP12", Base64.getEncoder().encodeToString(bundle.distributorP12))
            put("password", bundle.password)
        }
        certFileForDuid(bundle.duid).writeText(json.toString(2))
    }

    suspend fun getOrCreateCert(
        duid: String,
        onLog: (String) -> Unit,
        requestAuth: suspend () -> SamsungAuthInfo
    ): SamsungCertBundle = withContext(Dispatchers.IO) {
        loadSavedCert(duid)?.let {
            onLog("Using saved Samsung certificate for DUID $duid.")
            return@withContext it
        }

        onLog("Downloading Samsung Certificate Extension CAs...")
        ensureCertificateAuthorities(onLog)

        onLog("Waiting for Samsung account sign-in...")
        val auth = requestAuth()

        onLog("Generating RSA-2048 keys and CSRs for DUID $duid...")
        val randomBytes = ByteArray(18).also { SecureRandom().nextBytes(it) }
        val password = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes)

        val authorPair = generateRsa2048()
        val authorCsr = buildAuthorCsr(authorPair, "Moonlight")

        val distPair = generateRsa2048()
        val distCsr = buildDistributorCsr(distPair, auth.email, duid)

        onLog("Requesting Author certificate from Samsung...")
        val authorResp = HttpClient.postMultipart(
            url = "https://svdca.samsungqbe.com/apis/v3/authors",
            fields = listOf(
                "access_token" to auth.accessToken,
                "user_id" to auth.userId,
                "platform" to "VD"
            ),
            fileField = "csr",
            fileName = "author.csr",
            fileBytes = authorCsr.toByteArray(Charsets.UTF_8)
        )
        if (!authorResp.isOk) {
            throw InstallerException("Samsung Author certificate request failed (${authorResp.status}): ${authorResp.body}")
        }

        onLog("Requesting Distributor certificate from Samsung...")
        val distResp = HttpClient.postMultipart(
            url = "https://svdca.samsungqbe.com/apis/v3/distributors",
            fields = listOf(
                "access_token" to auth.accessToken,
                "user_id" to auth.userId,
                "platform" to "VD",
                "privilege_level" to "Partner",
                "developer_type" to "Individual"
            ),
            fileField = "csr",
            fileName = "distributor.csr",
            fileBytes = distCsr.toByteArray(Charsets.UTF_8)
        )
        if (!distResp.isOk) {
            throw InstallerException("Samsung Distributor certificate request failed (${distResp.status}): ${distResp.body}")
        }

        val authorLeaf = parseX509(authorResp.body)
        val authorCa = parseX509(File(caDir, AUTHOR_CA_NAME).readText())
        val distLeaf = parseX509(distResp.body)
        val distCaFile = File(caDir, PARTNER_CA_NAME).takeIf { it.exists() } ?: File(caDir, PUBLIC_CA_NAME)
        val distCa = parseX509(distCaFile.readText())

        val authorP12 = buildPkcs12("author", authorPair, listOf(authorLeaf, authorCa), password)
        val distP12 = buildPkcs12("distributor", distPair, listOf(distLeaf, distCa), password)

        val bundle = SamsungCertBundle(duid, authorP12, distP12, password)
        saveCert(bundle)
        onLog("Samsung certificates created and saved for DUID $duid.")
        bundle
    }

    private suspend fun ensureCertificateAuthorities(onLog: (String) -> Unit) {
        val required = listOf(AUTHOR_CA_NAME, PARTNER_CA_NAME, PUBLIC_CA_NAME)
        if (required.all { File(caDir, it).exists() }) return

        val repoUrl = try {
            val xml = HttpClient.get(EXTENSION_INFO_URL, timeoutMs = 15_000).body
            val match = Regex(
                """<extension\b[^>]*>[\s\S]*?<name>\s*Samsung Certificate Extension\s*</name>[\s\S]*?<repository>\s*([^<\s]+)\s*</repository>""",
                RegexOption.IGNORE_CASE
            ).find(xml)
            match?.groupValues?.get(1)?.trim().orEmpty().ifEmpty { FALLBACK_EXTENSION_URL }
        } catch (_: Exception) {
            FALLBACK_EXTENSION_URL
        }

        val tmpZip = File(context.cacheDir, "samsung-cert-ext.zip")
        try {
            HttpClient.downloadFile(repoUrl, tmpZip)
            val addonZip = extractFirstZipEntry(tmpZip.readBytes()) { it.endsWith(".zip", ignoreCase = true) }
                ?: throw InstallerException("Samsung Certificate Extension archive did not contain an add-on zip.")
            val jarBytes = extractFirstZipEntry(addonZip) { it.endsWith(".jar", ignoreCase = true) }
                ?: throw InstallerException("Samsung Certificate Extension add-on did not contain a jar.")

            caDir.mkdirs()
            var count = 0
            ZipInputStream(ByteArrayInputStream(jarBytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val name = entry.name.substringAfterLast('/')
                    if (!entry.isDirectory && (name.endsWith(".crt", true) || name.endsWith(".cer", true))) {
                        File(caDir, name).writeBytes(zis.readBytes())
                        count++
                    }
                    zis.closeEntry()
                }
            }
            if (count == 0) throw InstallerException("No CA certificates found inside Samsung Certificate Extension.")
            onLog("Downloaded $count Samsung CA certificate(s).")
        } finally {
            tmpZip.delete()
        }
    }

    private fun extractFirstZipEntry(zipBytes: ByteArray, predicate: (String) -> Boolean): ByteArray? {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory && predicate(entry.name)) {
                    return zis.readBytes()
                }
                zis.closeEntry()
            }
        }
        return null
    }

    private fun generateRsa2048(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        return kpg.generateKeyPair()
    }

    private fun buildAuthorCsr(pair: KeyPair, commonName: String): String {
        val subject = X500NameBuilder(BCStyle.INSTANCE)
            .addRDN(BCStyle.CN, commonName)
            .build()
        val builder = JcaPKCS10CertificationRequestBuilder(subject, pair.public)
        val signer = JcaContentSignerBuilder("SHA512withRSA").build(pair.private)
        return toPem(builder.build(signer))
    }

    private fun buildDistributorCsr(pair: KeyPair, email: String, duid: String): String {
        val subject: X500Name = X500NameBuilder(BCStyle.INSTANCE)
            .addRDN(BCStyle.CN, "TizenSDK")
            .addRDN(BCStyle.EmailAddress, email)
            .build()
        val builder = JcaPKCS10CertificationRequestBuilder(subject, pair.public)

        val san = GeneralNames(
            arrayOf(
                GeneralName(GeneralName.uniformResourceIdentifier, "URN:tizen:packageid="),
                GeneralName(GeneralName.uniformResourceIdentifier, "URN:tizen:deviceid=$duid")
            )
        )
        val extGen = ExtensionsGenerator()
        extGen.addExtension(Extension.subjectAlternativeName, false, san)
        builder.addAttribute(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest, extGen.generate())

        val signer = JcaContentSignerBuilder("SHA512withRSA").build(pair.private)
        return toPem(builder.build(signer))
    }

    private fun toPem(obj: Any): String {
        val sw = StringWriter()
        JcaPEMWriter(sw).use { it.writeObject(obj) }
        return sw.toString()
    }

    private fun parseX509(raw: String): X509Certificate {
        val cf = CertificateFactory.getInstance("X.509")
        val trimmed = raw.trim()
        val bytes = if (trimmed.contains("-----BEGIN CERTIFICATE-----")) {
            trimmed.toByteArray(Charsets.UTF_8)
        } else {
            val cleaned = trimmed.replace("\\s+".toRegex(), "")
            Base64.getDecoder().decode(cleaned)
        }
        return cf.generateCertificate(ByteArrayInputStream(bytes)) as X509Certificate
    }

    private fun buildPkcs12(
        alias: String,
        pair: KeyPair,
        chain: List<X509Certificate>,
        password: String
    ): ByteArray {
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        val pwd = password.toCharArray()
        ks.setKeyEntry(alias, pair.private, pwd, chain.toTypedArray())
        val out = ByteArrayOutputStream()
        ks.store(out, pwd)
        return out.toByteArray()
    }
}
