package citadel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test

class SessionTest {
    companion object {
        lateinit var aliceId: SecretKeys
        lateinit var bobId: SecretKeys

        @BeforeClass
        @JvmStatic
        fun keys() {
            aliceId = Citadel.generateKeys()
            bobId = Citadel.generateKeys()
        }
    }

    private fun b(s: String) = s.toByteArray()
    private fun s(b: ByteArray) = String(b)

    private fun assertFails(block: () -> Unit) {
        try {
            block()
            fail("ожидалась CitadelException")
        } catch (e: CitadelException) {
            // ok
        }
    }

    /** Новая переписка: Алиса пишет первой, Боб принимает. */
    private fun pair(): Triple<Session, Session, String> {
        val start = Session.start(aliceId, bobId.publicKeys, b("привет"))
        val acc = Session.accept(bobId, start.packet)
        return Triple(start.session, acc.session, s(acc.message))
    }

    @Test fun handshakeAuthenticatesSender() {
        val start = Session.start(aliceId, bobId.publicKeys, b("привет"))
        val alice = start.session
        val init = start.packet
        val acc = Session.accept(bobId, init)
        assertEquals("привет", s(acc.message))
        assertTrue(acc.sender.isFrom(aliceId.publicKeys))
        assertArrayEquals(alice.id, acc.session.id)
        assertArrayEquals(aliceId.publicKeys.fingerprint, acc.session.peerFingerprint)
        assertArrayEquals(bobId.publicKeys.fingerprint, alice.peerFingerprint)
        assertFails { Session.accept(aliceId, init) } // не тот получатель
    }

    @Test fun conversationManyTurns() {
        val (alice, bob, first) = pair()
        assertEquals("привет", first)
        repeat(6) { round ->
            val a1 = alice.encrypt(b("A$round-1"))
            val a2 = alice.encrypt(b("A$round-2"))
            assertEquals("A$round-1", s(bob.decrypt(a1)))
            assertEquals("A$round-2", s(bob.decrypt(a2)))
            val r = bob.encrypt(b("B$round"))
            assertEquals("B$round", s(alice.decrypt(r)))
        }
    }

    @Test fun metadataHidden() {
        val (alice, bob) = pair()
        // Сообщения разной длины (в пределах блока) и из разных цепочек — одного размера.
        val short = alice.encrypt(b("ок"))
        val longer = alice.encrypt(b("да, приду в 18:00, возьму с собой документы"))
        assertEquals(short.size, longer.size)
        bob.decrypt(short)
        bob.decrypt(longer)
        val reply = bob.encrypt(b("ок")) // новая цепочка, с обменом ключами
        assertEquals(short.size, reply.size)
        // Ни номера переписки, ни отпечатков в открытом виде.
        for (secret in listOf(alice.id, aliceId.publicKeys.fingerprint, bobId.publicKeys.fingerprint)) {
            assertFalse(contains(short, secret.copyOf(8)))
            assertFalse(contains(reply, secret.copyOf(8)))
        }
        // Длинное сообщение — следующий блок.
        assertTrue(alice.encrypt(ByteArray(300)).size > short.size)
    }

    @Test fun fixedSizeMessagesKeepTheSameLengthAcrossRatchetSteps() {
        val (alice, bob) = pair()
        val short = alice.encryptPadded(b("ок"), 4096)
        assertArrayEquals(b("ок"), bob.decrypt(short))
        val full = ByteArray(4092) { it.toByte() }
        val reply = bob.encryptPadded(full, 4096)
        assertEquals(short.size, reply.size)
        assertArrayEquals(full, alice.decrypt(reply))
    }

    @Test fun invalidFixedSizeDoesNotAdvanceTheSession() {
        val (alice, bob) = pair()
        val before = alice.encoded
        assertFails { alice.encryptPadded(ByteArray(0), 0) }
        assertFails { alice.encryptPadded(ByteArray(0), 257) }
        assertFails { alice.encryptPadded(ByteArray(253), 256) }
        assertArrayEquals(before, alice.encoded)
        assertArrayEquals(ByteArray(0), bob.decrypt(alice.encryptPadded(ByteArray(0), 256)))
    }

    private fun contains(hay: ByteArray, needle: ByteArray): Boolean =
        (0..hay.size - needle.size).any { i -> needle.indices.all { hay[i + it] == needle[it] } }

    @Test fun outOfOrderWithGapsInCurrentChain() {
        val (alice, bob) = pair()
        val m = (1..4).map { alice.encrypt(b("a$it")) }
        assertEquals("a2", s(bob.decrypt(m[1]))) // a1 пропущено
        assertEquals("a3", s(bob.decrypt(m[2]))) // следующее в той же цепочке
        assertEquals("a1", s(bob.decrypt(m[0])))
        assertEquals("a4", s(bob.decrypt(m[3])))
        assertFails { bob.decrypt(m[0]) }
    }

    @Test fun outOfOrderAndLostMessages() {
        val (alice, bob) = pair()
        val m = (1..5).map { alice.encrypt(b("a$it")) }
        assertEquals("a3", s(bob.decrypt(m[2])))
        assertEquals("a1", s(bob.decrypt(m[0])))
        assertEquals("a5", s(bob.decrypt(m[4])))
        // m[1] и m[3] «потерялись» — переписка идёт дальше.
        val r1 = bob.encrypt(b("b1"))
        val r2 = bob.encrypt(b("b2"))
        assertEquals("b2", s(alice.decrypt(r2)))
        val a6 = alice.encrypt(b("a6")) // новая цепочка Алисы
        assertEquals("b1", s(alice.decrypt(r1)))
        assertEquals("a6", s(bob.decrypt(a6)))
        // Опоздавшие из старой цепочки всё ещё читаются.
        assertEquals("a4", s(bob.decrypt(m[3])))
        assertEquals("a2", s(bob.decrypt(m[1])))
    }

    @Test fun replayRejected() {
        val (alice, bob) = pair()
        val m = alice.encrypt(b("однажды"))
        assertEquals("однажды", s(bob.decrypt(m)))
        assertFails { bob.decrypt(m) }
    }

    @Test fun tamperedMessageDoesNotBreakSession() {
        val (alice, bob) = pair()
        val m1 = alice.encrypt(b("1"))
        val m2 = alice.encrypt(b("2"))
        for (pos in listOf(10, 40, m1.size / 2, m1.size - 1)) {
            val bad = m1.copyOf().also { it[pos] = (it[pos].toInt() xor 1).toByte() }
            assertFails { bob.decrypt(bad) }
        }
        assertEquals("1", s(bob.decrypt(m1)))
        assertEquals("2", s(bob.decrypt(m2)))
        // Подделка с новым «ратчет-ключом» тоже не ломает состояние.
        val r = bob.encrypt(b("ok"))
        val bad = r.copyOf().also { it[30] = (it[30].toInt() xor 1).toByte() }
        assertFails { alice.decrypt(bad) }
        assertEquals("ok", s(alice.decrypt(r)))
    }

    @Test fun forwardSecrecy() {
        val (alice, bob) = pair()
        val old = alice.encrypt(b("старое"))
        assertEquals("старое", s(bob.decrypt(old)))
        repeat(2) {
            alice.decrypt(bob.encrypt(b("x")))
            bob.decrypt(alice.encrypt(b("y")))
        }
        // Злоумышленник украл ВСЁ текущее состояние Боба — старое сообщение всё равно не прочитать.
        val stolen = Session.restore(bob.encoded)
        assertFails { stolen.decrypt(old) }
    }

    @Test fun healsAfterStateTheft() {
        val (alice, bob) = pair()
        bob.decrypt(alice.encrypt(b("0")))
        // Кража состояния Алисы. Злоумышленник видит весь дальнейший трафик.
        val thief = Session.restore(alice.encoded)

        val b1 = bob.encrypt(b("b1"))
        assertEquals("b1", s(alice.decrypt(b1)))
        assertEquals("b1", s(thief.decrypt(b1))) // сразу после кражи — читает

        val a1 = alice.encrypt(b("a1")) // новая пара Алисы, её секрет вору неизвестен
        assertEquals("a1", s(bob.decrypt(a1)))
        val b2 = bob.encrypt(b("b2")) // Боб шифрует на новый ключ Алисы
        assertEquals("b2", s(alice.decrypt(b2)))
        // Защита восстановилась: украденное состояние бесполезно.
        assertFails { thief.decrypt(b2) }
        val a2 = alice.encrypt(b("a2"))
        assertEquals("a2", s(bob.decrypt(a2)))
    }

    @Test fun saveAndRestoreMidConversation() {
        val (alice, bob) = pair()
        bob.decrypt(alice.encrypt(b("1")))
        val saved = Citadel.encryptWithPassword(bob.encoded, "пароль".toCharArray(), strength = PasswordStrength.TEST)
        val bob2 = Session.restore(Citadel.decryptWithPassword(saved, "пароль".toCharArray()))
        val r = bob2.encrypt(b("после восстановления"))
        assertEquals("после восстановления", s(alice.decrypt(r)))
        assertEquals("2", s(bob2.decrypt(alice.encrypt(b("2")))))
    }

    @Test fun otherSessionRejected() {
        val (alice, bob) = pair()
        val (other, _) = pair()
        assertFails { bob.decrypt(other.encrypt(b("чужое"))) }
        assertEquals("своё", s(bob.decrypt(alice.encrypt(b("своё")))))
    }

    @Test fun tooManySkippedRejected() {
        val (alice, bob) = pair()
        repeat(1002) { alice.encrypt(b("x")) }
        assertFails { bob.decrypt(alice.encrypt(b("далеко"))) }
    }

    @Test fun messageOverhead() {
        val (alice, bob) = pair()
        bob.decrypt(alice.encrypt(b("hi")))
        val r = bob.encrypt(b("hi"))
        // Заголовок фиксированного размера (X25519 + ML-KEM-1024, без McEliece) + блок текста.
        assertTrue("size ${r.size}", r.size in 4300..5200)
    }
}
