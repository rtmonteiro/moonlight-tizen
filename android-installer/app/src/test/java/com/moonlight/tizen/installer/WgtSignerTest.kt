package com.moonlight.tizen.installer

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Security
import java.util.Date
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class WgtSignerTest {

    @Test
    fun parseMetadataAndSignWgt() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(BouncyCastleProvider())
        }

        val tmpDir = Files.createTempDirectory("wgt-signer-test").toFile()
        try {
            val inputWgt = File(tmpDir, "Moonlight.wgt")
            ZipOutputStream(inputWgt.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("config.xml"))
                zos.write(
                    """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <widget xmlns:tizen="http://tizen.org/ns/widgets" xmlns="http://www.w3.org/ns/widgets" id="http://samsung.tv/MoonlightWasm" version="2.0.0">
                        <tizen:application id="MoonLightS.MoonlightWasm" package="MoonLightS" required_version="5.5"/>
                    </widget>
                    """.trimIndent().toByteArray()
                )
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("index.html"))
                zos.write("<html><body>Moonlight</body></html>".toByteArray())
                zos.closeEntry()
            }

            val meta = WgtSigner.parseMetadata(inputWgt)
            assertEquals("MoonLightS", meta.packageId)
            assertEquals("MoonLightS.MoonlightWasm", meta.appId)
            assertEquals("2.0.0", meta.version)
            assertEquals("5.5", meta.requiredVersion)

            val p12 = createTestP12("secret")
            val bundle = SamsungCertBundle("TESTDUID123456", p12, p12, "secret")
            val signedWgt = File(tmpDir, "Moonlight-signed.wgt")
            WgtSigner.signWgt(inputWgt, signedWgt, bundle)

            val names = mutableSetOf<String>()
            var authorSig = ""
            var distSig = ""
            ZipInputStream(signedWgt.inputStream()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    names.add(entry.name)
                    if (entry.name == "author-signature.xml") authorSig = String(zis.readBytes())
                    if (entry.name == "signature1.xml") distSig = String(zis.readBytes())
                    zis.closeEntry()
                }
            }

            assertTrue(names.contains("author-signature.xml"))
            assertTrue(names.contains("signature1.xml"))
            assertTrue(names.contains("config.xml"))
            assertTrue(authorSig.contains("Id=\"AuthorSignature\""))
            assertTrue(distSig.contains("Id=\"DistributorSignature\""))
            assertTrue(distSig.contains("URI=\"author-signature.xml\""))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun createTestP12(password: String): ByteArray {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        val now = Date()
        val later = Date(now.time + 86_400_000L)
        val issuer = X500Name("CN=Test")
        val builder = JcaX509v3CertificateBuilder(issuer, BigInteger.ONE, now, later, issuer, kp.public)
        val cert = JcaX509CertificateConverter()
            .setProvider("BC")
            .getCertificate(builder.build(JcaContentSignerBuilder("SHA256withRSA").build(kp.private)))

        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry("test", kp.private, password.toCharArray(), arrayOf(cert))
        val out = ByteArrayOutputStream()
        ks.store(out, password.toCharArray())
        return out.toByteArray()
    }
}
