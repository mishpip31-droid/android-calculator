package citadel

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Сквозная проверка консольной программы: ключи, файлы, шифрование, подпись, разделение. */
class CliTest {
    @Test fun fullFlowWithoutPassword() {
        val dir = Files.createTempDirectory("citadel").toFile()
        fun p(name: String) = File(dir, name).path
        main(arrayOf("keygen", p("bob"), "--no-password"))
        // Регрессия: секретный ключ без пароля не должен сохраняться затёртым нулями.
        val key = File(p("bob.key")).readBytes()
        assertTrue(key.take(64).any { it != 0.toByte() })
        SecretKeys.decode(key)

        val text = "Тайна: 12345".toByteArray()
        File(p("in.txt")).writeBytes(text)
        main(arrayOf("encrypt", "--to", p("bob.pub"), p("in.txt"), p("msg.ctdl")))
        main(arrayOf("decrypt", "--key", p("bob.key"), p("msg.ctdl"), p("out.txt")))
        assertArrayEquals(text, File(p("out.txt")).readBytes())

        main(arrayOf("sign", "--key", p("bob.key"), p("in.txt")))
        assertTrue(Citadel.verify(text, File(p("in.txt.sig")).readBytes(), PublicKeys.decode(File(p("bob.pub")).readBytes())))

        main(arrayOf("split", "--threshold", "2", "--shares", "3", p("bob.key")))
        main(arrayOf("combine", p("restored.key"), p("bob.key.share3"), p("bob.key.share1")))
        assertArrayEquals(key, File(p("restored.key")).readBytes())
        dir.deleteRecursively()
    }
}
