package citadel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test

class PrekeyTest {
    companion object {
        lateinit var alice: SecretKeys
        lateinit var bob: SecretKeys
        lateinit var mallory: SecretKeys

        @BeforeClass
        @JvmStatic
        fun keys() {
            alice = Citadel.generateKeys()
            bob = Citadel.generateKeys()
            mallory = Citadel.generateKeys()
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

    @Test fun bundleSignedAndSerialized() {
        val store = PrekeyStore.create(bob, 5)
        val bundle = PrekeyBundle.decode(store.bundle(bob).encoded)
        assertEquals(5, bundle.oneTimeCount)
        assertTrue(bundle.isSignedBy(bob.publicKeys))
        assertFalse(bundle.isSignedBy(mallory.publicKeys))
        // Подменённый набор не принимается.
        val bad = store.bundle(bob).encoded.also { it[60] = (it[60].toInt() xor 1).toByte() }
        val tampered = runCatching { PrekeyBundle.decode(bad) }.getOrNull()
        if (tampered != null) assertFalse(tampered.isSignedBy(bob.publicKeys))
        assertFails { store.bundle(alice) }
    }

    @Test fun firstMessageWithPrekeys() {
        val store = PrekeyStore.create(bob, 3)
        val bundle = store.bundle(bob)
        val start = Session.start(alice, bob.publicKeys, "привет".toByteArray(), bundle)
        val acc = Session.accept(bob, start.packet, store)
        assertEquals("привет", String(acc.message))
        assertTrue(acc.sender.isFrom(alice.publicKeys))
        assertEquals(2, store.oneTimeLeft) // одноразовый ключ уничтожен
        // Дальше — обычная переписка.
        val r = acc.session.encrypt("ответ".toByteArray())
        assertEquals("ответ", String(start.session.decrypt(r)))
    }

    @Test fun forwardSecrecyOfFirstMessage() {
        val store = PrekeyStore.create(bob, 1)
        val start = Session.start(alice, bob.publicKeys, "секрет".toByteArray(), store.bundle(bob))
        Session.accept(bob, start.packet, store)
        // Позже злоумышленник украл ВСЁ: постоянные ключи Боба и его хранилище.
        val stolenStore = PrekeyStore.restore(store.encoded)
        assertFails { Session.accept(bob, start.packet, stolenStore) } // одноразового ключа уже нет
        assertFails { Session.accept(bob, start.packet) } // без хранилища тоже нельзя
    }

    @Test fun mitmBundleRejected() {
        // Злоумышленник подсовывает свой набор вместо набора Боба.
        val evil = PrekeyStore.create(mallory, 1).bundle(mallory)
        assertFails { Session.start(alice, bob.publicKeys, "x".toByteArray(), evil) }
    }

    @Test fun signedOnlyAndRotation() {
        val store = PrekeyStore.create(bob, 0)
        val oldBundle = store.bundle(bob)
        assertEquals(0, oldBundle.oneTimeCount)
        val s1 = Session.start(alice, bob.publicKeys, "1".toByteArray(), oldBundle)
        store.rotateSigned()
        // Сообщение «в пути» на предыдущий подписанный ключ ещё принимается.
        assertEquals("1", String(Session.accept(bob, s1.packet, store).message))
        store.rotateSigned()
        // После второй смены старый ключ уничтожен.
        val s2 = Session.start(alice, bob.publicKeys, "2".toByteArray(), oldBundle)
        assertFails { Session.accept(bob, s2.packet, store) }
    }

    @Test fun withoutPrekeysStillWorks() {
        val start = Session.start(alice, bob.publicKeys, "без набора".toByteArray())
        assertEquals("без набора", String(Session.accept(bob, start.packet).message))
    }

    @Test fun storePersistsUnderPassword() {
        val store = PrekeyStore.create(bob, 2)
        val bundle = store.bundle(bob)
        val saved = Citadel.encryptWithPassword(store.encoded, "п".toCharArray(), strength = PasswordStrength.TEST)
        val back = PrekeyStore.restore(Citadel.decryptWithPassword(saved, "п".toCharArray()))
        val start = Session.start(alice, bob.publicKeys, "ok".toByteArray(), bundle)
        assertArrayEquals("ok".toByteArray(), Session.accept(bob, start.packet, back).message)
    }
}
