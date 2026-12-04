package citadel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SeedTest {
    private val fixedSeed = ByteArray(32) { it.toByte() }

    private fun assertFails(block: () -> Unit) {
        try {
            block()
            fail("ожидалась CitadelException")
        } catch (e: CitadelException) {
            // ok
        }
    }

    @Test fun sameSeedSameKeys() {
        val a = Citadel.keysFromSeed(fixedSeed)
        val b = Citadel.keysFromSeed(fixedSeed)
        assertArrayEquals(a.publicKeys.encoded, b.publicKeys.encoded)
        assertArrayEquals(a.encoded, b.encoded)
        val c = Citadel.keysFromSeed(ByteArray(32) { (it + 1).toByte() })
        assertFalse(a.publicKeys.fingerprint.contentEquals(c.publicKeys.fingerprint))
    }

    /**
     * Тестовый вектор: из этого зерна ВСЕГДА должны получаться ровно эти ключи.
     * Если тест упал после обновления Bouncy Castle — вывод ключей изменился,
     * и старые 24 слова перестали бы работать. Обновлять библиотеку в таком случае нельзя.
     */
    @Test fun seedTestVector() {
        val keys = Citadel.keysFromSeed(fixedSeed)
        assertEquals(EXPECTED_FINGERPRINT, keys.publicKeys.fingerprint.toHex())
    }

    @Test fun keysFromSeedWork() {
        val keys = Citadel.keysFromSeed(fixedSeed)
        val msg = "проверка".toByteArray()
        assertArrayEquals(msg, Citadel.decrypt(Citadel.encrypt(msg, keys.publicKeys, keys), keys).message)
        assertTrue(Citadel.verify(msg, Citadel.sign(msg, keys), keys.publicKeys))
    }

    @Test fun compactKeyFile() {
        val keys = Citadel.generateKeys()
        val compact = keys.compactEncoded
        assertEquals(6 + 32, compact.size)
        val back = SecretKeys.decode(compact)
        assertArrayEquals(keys.publicKeys.fingerprint, back.publicKeys.fingerprint)
        // Полный формат по-прежнему читается
        assertArrayEquals(keys.publicKeys.fingerprint, SecretKeys.decode(keys.encoded).publicKeys.fingerprint)
    }

    @Test fun mnemonicRoundTrip() {
        val keys = Citadel.generateKeys()
        val words = keys.recoveryWords()
        assertEquals(24, words.size)
        val restored = Citadel.keysFromWords(words.joinToString(" "))
        assertArrayEquals(keys.publicKeys.fingerprint, restored.publicKeys.fingerprint)
        // Регистр и лишние пробелы не важны
        val messy = "  " + words.joinToString("   ") { it.uppercase() } + "\n"
        assertArrayEquals(keys.publicKeys.fingerprint, Citadel.keysFromWords(messy).publicKeys.fingerprint)
    }

    @Test fun bip39OfficialVector() {
        // Официальный тестовый вектор BIP39 (trezor/python-mnemonic, 256 бит):
        val entropy = ByteArray(32) { 0x7f }
        assertEquals(
            "legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth useful " +
                "legal winner thank year wave sausage worth title",
            Mnemonic.encode(entropy).joinToString(" "),
        )
        val zero = ByteArray(32)
        assertEquals(List(23) { "abandon" } + "art", Mnemonic.encode(zero))
    }

    @Test fun mnemonicErrorsDetected() {
        val words = Citadel.generateKeys().recoveryWords().toMutableList()
        assertFails { Mnemonic.decode(words.take(23)) }
        val swapped = words.toMutableList().also { val t = it[0]; it[0] = it[1]; it[1] = t }
        if (swapped != words) assertFails { Mnemonic.decode(swapped) }
        val typo = words.toMutableList().also { it[5] = "notaword" }
        try {
            Mnemonic.decode(typo)
            fail()
        } catch (e: CitadelException) {
            assertTrue(e.message!!.contains("№6"))
        }
    }

    @Test fun honeyLock() {
        val keys = Citadel.generateKeys()
        val pw = "правильный пароль".toCharArray()
        val locked = Citadel.honeyLock(keys, pw, PasswordStrength.TEST)
        assertEquals(6 + 4 + 4 + 1 + 32 + 32, locked.size)
        val right = Citadel.honeyUnlock(locked, pw)
        assertArrayEquals(keys.publicKeys.fingerprint, right.publicKeys.fingerprint)
        // Неверный пароль: никакой ошибки — просто другие, полноценные ключи.
        val wrong = Citadel.honeyUnlock(locked, "неправильный".toCharArray())
        assertFalse(keys.publicKeys.fingerprint.contentEquals(wrong.publicKeys.fingerprint))
        val m = "x".toByteArray()
        assertArrayEquals(m, Citadel.decrypt(Citadel.encrypt(m, wrong.publicKeys), wrong).message)
    }

    companion object {
        const val EXPECTED_FINGERPRINT = "cebae7f9a13c036e1db9643f6a10cd2e4b18c0c8f6353b37b17bf42a68c9def3"
    }
}
