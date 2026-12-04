package citadel

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test

/**
 * Фаззинг: тысячи случайно испорченных файлов каждого формата. Разрешено только одно:
 * аккуратный отказ CitadelException (или верный результат, если порча случайно ничего не изменила).
 * Любое другое исключение, зависание или нехватка памяти — ошибка.
 * Число итераций: переменная FUZZ_ITERATIONS (по умолчанию 100 на формат).
 */
class FuzzTest {
    companion object {
        lateinit var alice: SecretKeys
        lateinit var bob: SecretKeys
        private val PW = "fuzz".toCharArray()
        private const val CAP_KIB = 4 * 1024 // подделанный заголовок не должен занять больше 4 МиБ
        val iterations = System.getenv("FUZZ_ITERATIONS")?.toIntOrNull() ?: 100
        private val rnd = Random(20261204)

        @BeforeClass
        @JvmStatic
        fun keys() {
            alice = Citadel.generateKeys()
            bob = Citadel.generateKeys()
        }
    }

    private fun mutate(d: ByteArray): ByteArray {
        if (d.isEmpty()) return byteArrayOf(rnd.nextInt().toByte())
        val b = d.copyOf()
        return when (rnd.nextInt(8)) {
            0 -> b.also { val i = rnd.nextInt(b.size); b[i] = (b[i].toInt() xor (1 shl rnd.nextInt(8))).toByte() }
            1 -> b.also { repeat(rnd.nextInt(1, 9)) { val i = rnd.nextInt(b.size); b[i] = rnd.nextInt().toByte() } }
            2 -> b.copyOf(rnd.nextInt(b.size)) // обрезка
            3 -> { val i = rnd.nextInt(b.size + 1); b.copyOfRange(0, i) + Random.nextBytes(rnd.nextInt(1, 64)) + b.copyOfRange(i, b.size) }
            4 -> { val i = rnd.nextInt(b.size); val j = minOf(b.size, i + rnd.nextInt(1, 300)); b.copyOfRange(0, i) + b.copyOfRange(j, b.size) }
            5 -> b.also { val i = rnd.nextInt(b.size); val n = minOf(b.size - i, rnd.nextInt(1, 64)); b.fill(0, i, i + n) }
            6 -> b.also { // длина-префикс «взрывается»
                val i = rnd.nextInt(maxOf(1, minOf(b.size - 4, 200)))
                for (k in 0 until 4) if (i + k < b.size) b[i + k] = 0x7F
            }
            else -> b + b.copyOfRange(0, minOf(b.size, rnd.nextInt(1, 100)))
        }
    }

    /** Порча → только CitadelException (или успех, если результат совпал с исходным). */
    private fun fuzz(name: String, sample: ByteArray, expected: ByteArray?, open: (ByteArray) -> ByteArray?) {
        repeat(iterations) {
            val m = mutate(sample)
            try {
                val out = open(m)
                if (m.contentEquals(sample) || expected == null) return@repeat
                if (out != null && !out.contentEquals(expected)) fail("$name: испорченный файл расшифровался в другие данные")
            } catch (e: CitadelException) {
                // аккуратный отказ — ожидаемо
            } catch (e: Throwable) {
                throw AssertionError("$name: неожиданное ${e::class.java.simpleName}: ${e.message}", e)
            }
        }
    }

    private val msg = "fuzz me".toByteArray()

    @Test fun sealedAndSigned() {
        val sealed = Citadel.encrypt(msg, bob.publicKeys, alice)
        fuzz("sealed", sealed, msg) { Citadel.decrypt(it, bob).message }
    }

    @Test fun password() {
        val ct = Citadel.encryptWithPassword(msg, PW, strength = PasswordStrength.TEST)
        fuzz("password", ct, msg) { Citadel.decryptWithPassword(it, PW, maxMemoryKiB = CAP_KIB) }
    }

    @Test fun streams() {
        val data = Prim.random(5000)
        val s = ByteArrayOutputStream().also { CitadelStream.encrypt(ByteArrayInputStream(data), 5000, it, bob.publicKeys) }.toByteArray()
        fuzz("stream", s, data) { m -> ByteArrayOutputStream().also { CitadelStream.decrypt(ByteArrayInputStream(m), it, bob) }.toByteArray() }
        val p = ByteArrayOutputStream().also {
            CitadelStream.encryptWithPassword(ByteArrayInputStream(data), 5000, it, PW, strength = PasswordStrength.TEST)
        }.toByteArray()
        fuzz("stream-pw", p, data) { m ->
            ByteArrayOutputStream().also { CitadelStream.decryptWithPassword(ByteArrayInputStream(m), it, PW, maxMemoryKiB = CAP_KIB) }.toByteArray()
        }
    }

    @Test fun signaturesNeverAcceptForgery() {
        val sig = Citadel.sign(msg, alice)
        repeat(iterations) {
            val m = mutate(sig)
            try {
                val ok = Citadel.verify(msg, m, alice.publicKeys)
                if (ok && !m.contentEquals(sig)) {
                    // Допустимо только если подписи не изменены (порча вне подписей невозможна — формат строгий)
                    fail("испорченная подпись принята")
                }
            } catch (e: Throwable) {
                throw AssertionError("verify бросил ${e::class.java.simpleName}", e)
            }
        }
    }

    @Test fun keysAndFormats() {
        fuzz("public key", alice.publicKeys.encoded, null) { PublicKeys.decode(it); null }
        fuzz("seed key", alice.compactEncoded, null) { SecretKeys.decode(it); null }
        fuzz("honey", Citadel.honeyLock(alice, PW, PasswordStrength.TEST), null) {
            Citadel.honeyUnlock(it, PW, maxMemoryKiB = CAP_KIB); null
        }
        val shares = Citadel.split(Prim.random(48), 2, 3)
        fuzz("share", shares[0], null) { Citadel.combine(listOf(it, shares[1])); null }
        fuzz("mnemonic", alice.recoveryWords().joinToString(" ").toByteArray(), null) {
            Mnemonic.decode(String(it, Charsets.ISO_8859_1)); null
        }
    }

    @Test fun sessionsSurviveGarbage() {
        val store = PrekeyStore.create(bob, 3)
        val bundle = store.bundle(bob)
        fuzz("prekey bundle", bundle.encoded, null) { PrekeyBundle.decode(it); null }
        val start = Session.start(alice, bob.publicKeys, msg, bundle)
        fuzz("session init", start.packet, msg) { Session.accept(bob, it, PrekeyStore.restore(store.encoded)).message }
        val acc = Session.accept(bob, start.packet, store)
        val packet = start.session.encrypt("второе".toByteArray())
        fuzz("session message", packet, "второе".toByteArray()) { acc.session.decrypt(it) }
        fuzz("session state", acc.session.encoded, null) { Session.restore(it); null }
        // После всех испорченных пакетов переписка цела.
        assertArrayEquals("второе".toByteArray(), acc.session.decrypt(packet))
        assertEquals("ответ", String(start.session.decrypt(acc.session.encrypt("ответ".toByteArray()))))
    }
}
