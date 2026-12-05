package citadel

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** Подписи выпусков: встроенный ключ CI, верная подпись, подделка, отсутствие подписи. */
class ReleaseTest {
    private fun fixture(): File {
        val dir = Files.createTempDirectory("release").toFile()
        for (name in listOf("fixture.txt", "fixture.txt.sig")) {
            val bytes = javaClass.getResourceAsStream("/citadel/release/$name")!!.use { it.readBytes() }
            File(dir, name).writeBytes(bytes)
        }
        return File(dir, "fixture.txt")
    }

    private fun status(checks: List<Release.Check>, key: Release.Key) = checks.first { it.key === key }.status

    @Test fun builtInCiKeyMatchesPinnedFingerprint() {
        val pub = Release.CI.publicKeys
        assertNotNull(pub)
        assertEquals(Release.CI.fingerprint, pub!!.fingerprintText)
    }

    @Test fun genuineSignatureIsValid() {
        val checks = Release.verify(fixture())
        assertEquals(Release.Status.VALID, status(checks, Release.CI))
        assertEquals(Release.Status.NO_KEY, status(checks, Release.OWNER))
    }

    @Test fun modifiedFileIsRejected() {
        val f = fixture()
        f.appendText("закладка")
        assertEquals(Release.Status.INVALID, status(Release.verify(f), Release.CI))
    }

    @Test fun signatureByAnotherKeyIsRejected() {
        val f = fixture()
        File(f.path + ".sig").writeBytes(Citadel.sign(f.readBytes(), Citadel.generateKeys()))
        assertEquals(Release.Status.INVALID, status(Release.verify(f), Release.CI))
    }

    @Test fun missingSignatureIsReported() {
        val f = fixture()
        File(f.path + ".sig").delete()
        assertEquals(Release.Status.MISSING, status(Release.verify(f), Release.CI))
    }
}
