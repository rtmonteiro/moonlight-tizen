package com.moonlight.tizen.installer

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class WgtMetadata(
    val packageId: String,
    val appId: String,
    val version: String,
    val requiredVersion: String
)

object WgtSigner {
    private const val AUTHOR_PROP_DIGEST =
        "aXbSAVgmAz0GsBUeZ1UmNDRrxkWhDUVGb45dZcNRq429wX3X+x6kaXT3NdNDTSNVTU+ypkysPMGvQY10fG1EWQ=="
    private const val DISTRIBUTOR_PROP_DIGEST =
        "/r5npk2VVA46QFJnejgONBEh4BWtjrtu9x/IFeLksjWyGmB/cMWKSJWQl7aU3YRQRZ3AesG8gF7qGyvKX9Snig=="

    fun parseMetadata(wgtFile: File): WgtMetadata {
        ZipInputStream(wgtFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory && entry.name == "config.xml") {
                    val xml = String(zis.readBytes(), Charsets.UTF_8)
                    val packageId = Regex("""<tizen:application\b[^>]*\bpackage="([^"]+)"""")
                        .find(xml)?.groupValues?.get(1).orEmpty()
                    val appId = Regex("""<tizen:application\b[^>]*\bid="([^"]+)"""")
                        .find(xml)?.groupValues?.get(1).orEmpty()
                    val requiredVersion = Regex("""<tizen:application\b[^>]*\brequired_version="([^"]+)"""")
                        .find(xml)?.groupValues?.get(1).orEmpty()
                    val version = Regex("""<widget\b[^>]*\bversion="([^"]+)"""")
                        .find(xml)?.groupValues?.get(1).orEmpty()
                    if (packageId.isEmpty() && appId.isEmpty()) {
                        throw InstallerException("config.xml in ${wgtFile.name} is missing tizen:application.")
                    }
                    return WgtMetadata(packageId, appId, version, requiredVersion)
                }
                zis.closeEntry()
            }
        }
        throw InstallerException("Invalid WGT package: config.xml not found in ${wgtFile.name}.")
    }

    fun signWgt(inputWgt: File, outputWgt: File, certs: SamsungCertBundle): File {
        val entries = LinkedHashMap<String, ByteArray>()
        ZipInputStream(inputWgt.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory &&
                    entry.name != "author-signature.xml" &&
                    entry.name != "signature1.xml"
                ) {
                    entries[entry.name] = zis.readBytes()
                }
                zis.closeEntry()
            }
        }

        val authorXml = buildSignatureXml(
            id = "AuthorSignature",
            role = "author",
            propDigest = AUTHOR_PROP_DIGEST,
            files = entries,
            p12Bytes = certs.authorP12,
            password = certs.password
        )
        entries["author-signature.xml"] = authorXml.toByteArray(Charsets.UTF_8)

        val distributorXml = buildSignatureXml(
            id = "DistributorSignature",
            role = "distributor",
            propDigest = DISTRIBUTOR_PROP_DIGEST,
            files = entries,
            p12Bytes = certs.distributorP12,
            password = certs.password
        )

        outputWgt.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(outputWgt).buffered()).use { zos ->
            fun put(name: String, data: ByteArray) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
            put("signature1.xml", distributorXml.toByteArray(Charsets.UTF_8))
            put("author-signature.xml", entries.getValue("author-signature.xml"))
            for ((name, data) in entries) {
                if (name != "author-signature.xml") put(name, data)
            }
        }
        return outputWgt
    }

    private fun buildSignatureXml(
        id: String,
        role: String,
        propDigest: String,
        files: Map<String, ByteArray>,
        p12Bytes: ByteArray,
        password: String
    ): String {
        val ks = KeyStore.getInstance("PKCS12")
        val pwd = password.toCharArray()
        ks.load(ByteArrayInputStream(p12Bytes), pwd)
        val alias = ks.aliases().nextElement()
        val privateKey = ks.getKey(alias, pwd) as PrivateKey
        val chain = ks.getCertificateChain(alias).map { it as X509Certificate }

        val references = buildString {
            for ((uri, data) in files) {
                val digest = sha512Base64(data)
                append("<Reference URI=\"${escapeXmlAttr(uri)}\">\n")
                append("<DigestMethod Algorithm=\"http://www.w3.org/2001/04/xmlenc#sha512\"></DigestMethod>\n")
                append("<DigestValue>${wrap76(digest)}</DigestValue>\n")
                append("</Reference>\n")
            }
            append("<Reference URI=\"#prop\">\n")
            append("<Transforms>\n")
            append("<Transform Algorithm=\"http://www.w3.org/2006/12/xml-c14n11\"></Transform>\n")
            append("</Transforms>\n")
            append("<DigestMethod Algorithm=\"http://www.w3.org/2001/04/xmlenc#sha512\"></DigestMethod>\n")
            append("<DigestValue>${wrap76(propDigest)}</DigestValue>\n")
            append("</Reference>\n")
        }

        val signedInfoBody =
            "<CanonicalizationMethod Algorithm=\"http://www.w3.org/2001/10/xml-exc-c14n#\"></CanonicalizationMethod>\n" +
                "<SignatureMethod Algorithm=\"http://www.w3.org/2001/04/xmldsig-more#rsa-sha512\"></SignatureMethod>\n" +
                references

        // Canonical form of <SignedInfo> under xml-exc-c14n# with default xmldsig namespace
        val canonicalSignedInfo =
            "<SignedInfo xmlns=\"http://www.w3.org/2000/09/xmldsig#\">\n" +
                signedInfoBody +
                "</SignedInfo>"

        val sig = Signature.getInstance("SHA512withRSA")
        sig.initSign(privateKey)
        sig.update(canonicalSignedInfo.toByteArray(Charsets.UTF_8))
        val signatureValue = Base64.getEncoder().encodeToString(sig.sign())

        val keyInfo = buildString {
            append("<KeyInfo>\n<X509Data>")
            for (cert in chain) {
                val b64 = Base64.getEncoder().encodeToString(cert.encoded)
                append("\n<X509Certificate>\n${wrap76(b64)}\n</X509Certificate>")
            }
            append("\n</X509Data>\n</KeyInfo>\n")
        }

        return "<Signature xmlns=\"http://www.w3.org/2000/09/xmldsig#\" Id=\"$id\">\n" +
            "<SignedInfo>\n" +
            signedInfoBody +
            "</SignedInfo>\n" +
            "<SignatureValue>\n${wrap76(signatureValue)}\n</SignatureValue>\n" +
            keyInfo +
            "<Object Id=\"prop\">" +
            "<SignatureProperties xmlns:dsp=\"http://www.w3.org/2009/xmldsig-properties\">" +
            "<SignatureProperty Id=\"profile\" Target=\"#$id\">" +
            "<dsp:Profile URI=\"http://www.w3.org/ns/widgets-digsig#profile\"></dsp:Profile>" +
            "</SignatureProperty>" +
            "<SignatureProperty Id=\"role\" Target=\"#$id\">" +
            "<dsp:Role URI=\"http://www.w3.org/ns/widgets-digsig#role-$role\"></dsp:Role>" +
            "</SignatureProperty>" +
            "<SignatureProperty Id=\"identifier\" Target=\"#$id\">" +
            "<dsp:Identifier></dsp:Identifier></SignatureProperty></SignatureProperties></Object>\n" +
            "</Signature>\n"
    }

    private fun sha512Base64(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-512").digest(data)
        return Base64.getEncoder().encodeToString(digest)
    }

    private fun wrap76(s: String): String = s.chunked(76).joinToString("\n")

    private fun escapeXmlAttr(s: String): String = s
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}
