package citadel

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test

class StreamTest {
    companion object {
        lateinit var bob: SecretKeys
        lateinit var eve: SecretKeys
        private val PW = "пароль для потока".toCharArray()
        private const val C = CitadelStream.CHUNK

        @BeforeClass
        @JvmStatic
        fun keys() {
            bob = Citadel.generateKeys()
            eve = Citadel.generateKeys()
        }
    }

    private fun assertFails(block: () -> Unit) {
        try {
            block()
            fail("ожидалась CitadelException")
        } catch (e: CitadelException) {
            // ok
        }
    }

    private fun enc(data: ByteArray): ByteArray = ByteArrayOutputStream().also {
        CitadelStream.encrypt(ByteArrayInputStream(data), data.size.toLong(), it, bob.publicKeys)
    }.toByteArray()

    private fun dec(ct: ByteArray, who: SecretKeys = bob): ByteArray = ByteArrayOutputStream().also {
        CitadelStream.decrypt(ByteArrayInputStream(ct), it, who)
    }.toByteArray()

    private fun encPw(data: ByteArray): ByteArray = ByteArrayOutputStream().also {
        CitadelStream.encryptWithPassword(ByteArrayInputStream(data), data.size.toLong(), it, PW, strength = PasswordStrength.TEST)
    }.toByteArray()

    private fun decPw(ct: ByteArray): ByteArray = ByteArrayOutputStream().also {
        CitadelStream.decryptWithPassword(ByteArrayInputStream(ct), it, PW)
    }.toByteArray()

    @Test fun roundTripAllSizes() {
        for (size in listOf(0, 1, 100, C - 9, C - 8, C - 7, C, C + 1, 3 * C + 123)) {
            val data = Prim.random(size)
            assertArrayEquals("size $size", data, dec(enc(data)))
            assertArrayEquals("pw size $size", data, decPw(encPw(data)))
        }
    }

    @Test fun wrongKeyRejected() {
        assertFails { dec(enc(Prim.random(1000)), eve) }
    }

    /** Части потока по паролю: заголовок 52 байта + тег 32, дальше u32 длина ‖ шифротекст. */
    private fun chunks(ct: ByteArray): List<IntRange> {
        val out = ArrayList<IntRange>()
        var p = 52 + 32
        while (p < ct.size) {
            val len = ((ct[p].toInt() and 0xFF) shl 24) or ((ct[p + 1].toInt() and 0xFF) shl 16) or
                ((ct[p + 2].toInt() and 0xFF) shl 8) or (ct[p + 3].toInt() and 0xFF)
            out += p until p + 4 + len
            p += 4 + len
        }
        return out
    }

    @Test fun tamperTruncateReorderAppend() {
        val data = Prim.random(3 * C + 500)
        val ct = encPw(data)
        val parts = chunks(ct)
        assertEquals(4, parts.size)
        // Изменён любой байт: заголовок, тег, каждая часть.
        for (pos in listOf(10, 60, 90, parts[1].first + 40, parts[3].last)) {
            val bad = ct.copyOf().also { it[pos] = (it[pos].toInt() xor 1).toByte() }
            assertFails { decPw(bad) }
        }
        // Отрезана последняя часть / обрыв посередине.
        assertFails { decPw(ct.copyOf(parts[2].last + 1)) }
        assertFails { decPw(ct.copyOf(parts[1].first + 100)) }
        // Переставлены части 2 и 3.
        val swapped = ct.copyOfRange(0, parts[1].first) + ct.copyOfRange(parts[2].first, parts[2].last + 1) +
            ct.copyOfRange(parts[1].first, parts[1].last + 1) + ct.copyOfRange(parts[3].first, ct.size)
        assertFails { decPw(swapped) }
        // Выкинута средняя часть.
        val dropped = ct.copyOfRange(0, parts[1].first) + ct.copyOfRange(parts[2].first, ct.size)
        assertFails { decPw(dropped) }
        // Лишние байты в конце.
        assertFails { decPw(ct + byteArrayOf(0)) }
    }

    @Test fun lengthHidden() {
        assertEquals(enc(ByteArray(10_000)).size, enc(ByteArray(10_200)).size) // одна «ступенька» Padmé (10 240)
    }

    @Test fun passwordMemoryCap() {
        val ct = ByteArrayOutputStream().also {
            CitadelStream.encryptWithPassword(ByteArrayInputStream(ByteArray(10)), 10, it, PW, strength = PasswordStrength.MOBILE)
        }.toByteArray()
        // Файл требует 256 МиБ, а на «телефоне» разрешено 64 МиБ — отказ без попытки занять память.
        try {
            CitadelStream.decryptWithPassword(ByteArrayInputStream(ct), ByteArrayOutputStream(), PW, maxMemoryKiB = 64 * 1024)
            fail()
        } catch (e: CitadelException) {
            assertTrue(e.message!!.contains("МиБ"))
        }
    }

    @Test fun bigFileConstantMemory() {
        // 48 МиБ потоком, без хранения целиком: источник генерирует данные, приёмник считает хеш.
        val size = 48L shl 20
        fun source(): InputStream = object : InputStream() {
            var left = size
            val rnd = java.util.Random(7)
            override fun read(): Int = if (left-- > 0) rnd.nextInt(256) else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left <= 0) return -1
                val n = minOf(len.toLong(), left).toInt()
                val tmp = ByteArray(n).also { rnd.nextBytes(it) }
                System.arraycopy(tmp, 0, b, off, n)
                left -= n
                return n
            }
        }
        val encrypted = java.io.File.createTempFile("citadel", ".ctdl")
        try {
            encrypted.outputStream().buffered().use { CitadelStream.encrypt(source(), size, it, bob.publicKeys) }
            val digestOut = HashingSink()
            val n = encrypted.inputStream().buffered().use { CitadelStream.decrypt(it, digestOut, bob) }
            assertEquals(size, n)
            assertArrayEquals(CitadelStream.sha3_512(source()), digestOut.digest())
        } finally {
            encrypted.delete()
        }
    }

    private class HashingSink : OutputStream() {
        private val d = org.bouncycastle.crypto.digests.SHA3Digest(512)
        override fun write(b: Int) = d.update(b.toByte())
        override fun write(b: ByteArray, off: Int, len: Int) = d.update(b, off, len)
        fun digest() = ByteArray(64).also { d.doFinal(it, 0) }
    }

    @Test fun streamSignatureEqualsInMemory() {
        val data = Prim.random(2 * C + 7)
        val sig = Citadel.sign(ByteArrayInputStream(data), bob)
        assertTrue(Citadel.verify(data, sig, bob.publicKeys))
        assertTrue(Citadel.verify(ByteArrayInputStream(data), Citadel.sign(data, bob), bob.publicKeys))
        data[5] = (data[5] + 1).toByte()
        assertTrue(!Citadel.verify(ByteArrayInputStream(data), sig, bob.publicKeys))
    }
}
