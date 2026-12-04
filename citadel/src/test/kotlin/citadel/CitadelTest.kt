package citadel

import org.bouncycastle.util.encoders.Hex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test

class CitadelTest {
    companion object {
        // Генерация (особенно McEliece) небыстрая — ключи общие для всех тестов.
        lateinit var alice: SecretKeys
        lateinit var bob: SecretKeys

        @BeforeClass
        @JvmStatic
        fun keys() {
            alice = Citadel.generateKeys()
            bob = Citadel.generateKeys()
        }
    }

    private val msg = "Секретное сообщение: 42 ✓".toByteArray()

    private fun assertFails(block: () -> Unit) {
        try {
            block()
            fail("ожидалась CitadelException")
        } catch (e: CitadelException) {
            // ok
        }
    }

    // ---------- Сами примитивы: официальные тестовые векторы ----------

    @Test fun aesGcmSivMatchesRfc8452() {
        // RFC 8452, приложение C.2, первый вектор с 256-битным ключом и пустым текстом.
        val key = Hex.decode("0100000000000000000000000000000000000000000000000000000000000000")
        val nonce = Hex.decode("030000000000000000000000")
        val ct = Prim.aesGcmSiv(true, key, nonce, ByteArray(0), ByteArray(0))
        assertEquals("07f5f4169bbf55a8400cd47ea6fd400f", Hex.toHexString(ct))
    }

    @Test fun chaCha20Poly1305MatchesRfc8439() {
        // RFC 8439, раздел 2.8.2.
        val key = Hex.decode("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        val nonce = Hex.decode("070000004041424344454647")
        val aad = Hex.decode("50515253c0c1c2c3c4c5c6c7")
        val pt = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it."
            .toByteArray()
        val out = Prim.chaCha20Poly1305(true, key, nonce, aad, pt)
        assertEquals("1ae10b594f09e26a7e902ecbd0600691", Hex.toHexString(out.copyOfRange(out.size - 16, out.size)))
        assertEquals("d31a8d34648e60db7b86afbc53ef7ec2", Hex.toHexString(out.copyOfRange(0, 16)))
    }

    // ---------- Шифрование по ключу ----------

    @Test fun encryptDecrypt() {
        val sealed = Citadel.encrypt(msg, bob.publicKeys)
        val d = Citadel.decrypt(sealed, bob)
        assertArrayEquals(msg, d.message)
        assertNull(d.signer)
    }

    @Test fun signedMessageRevealsSender() {
        val sealed = Citadel.encrypt(msg, bob.publicKeys, sender = alice)
        val d = Citadel.decrypt(sealed, bob)
        assertArrayEquals(msg, d.message)
        assertNotNull(d.signer)
        assertArrayEquals(alice.publicKeys.fingerprint, d.signer!!.fingerprint)
        assertTrue(d.signer!!.isFrom(alice.publicKeys))
        assertFalse(d.signer!!.isFrom(bob.publicKeys))
        // В сообщение кладутся только ключи подписи, а не весь ключ с McEliece (~1 МБ).
        assertTrue("signed size ${sealed.size}", sealed.size < 150_000)
    }

    @Test fun eachEncryptionIsDifferent() {
        val a = Citadel.encrypt(msg, bob.publicKeys)
        val b = Citadel.encrypt(msg, bob.publicKeys)
        assertFalse(a.contentEquals(b))
    }

    @Test fun wrongRecipientCannotDecrypt() {
        val sealed = Citadel.encrypt(msg, bob.publicKeys)
        assertFails { Citadel.decrypt(sealed, alice) }
    }

    @Test fun anyModifiedByteIsDetected() {
        val sealed = Citadel.encrypt(msg, bob.publicKeys, sender = alice)
        // Портим байты по всему файлу: заголовок, шифротексты KEM, соль, данные, тег.
        val positions = (6 until sealed.size step maxOf(1, sealed.size / 300)) + listOf(sealed.size - 1)
        for (pos in positions) {
            val bad = sealed.copyOf()
            bad[pos] = (bad[pos].toInt() xor 0x01).toByte()
            try {
                Citadel.decrypt(bad, bob)
                fail("изменение байта $pos не обнаружено")
            } catch (e: CitadelException) {
                // ok
            }
        }
    }

    @Test fun truncationAndGarbageRejected() {
        val sealed = Citadel.encrypt(msg, bob.publicKeys)
        for (len in listOf(0, 5, 6, 40, sealed.size / 2, sealed.size - 1)) {
            assertFails { Citadel.decrypt(sealed.copyOf(len), bob) }
        }
        assertFails { Citadel.decrypt(sealed + byteArrayOf(0), bob) }
        assertFails { Citadel.decrypt(ByteArray(1000) { it.toByte() }, bob) }
    }

    @Test fun emptyAndLargeMessages() {
        assertArrayEquals(ByteArray(0), Citadel.decrypt(Citadel.encrypt(ByteArray(0), bob.publicKeys), bob).message)
        val big = Prim.random(3_000_000)
        assertArrayEquals(big, Citadel.decrypt(Citadel.encrypt(big, bob.publicKeys), bob).message)
    }

    @Test fun lengthIsHiddenByPadding() {
        val a = Citadel.encrypt(ByteArray(1000), bob.publicKeys)
        val b = Citadel.encrypt(ByteArray(1010), bob.publicKeys)
        assertEquals(a.size, b.size)
    }

    // ---------- Склейка ключей: важен каждый из четырёх замков ----------

    @Test fun combinerDependsOnEverySecretAndCiphertext() {
        val ss = List(4) { Prim.random(32) }
        val ct = List(4) { Prim.random(100) }
        val fp = Prim.random(32)
        val base = HybridKem.combine(ss, ct, fp)
        assertEquals(64, base.size)
        for (i in 0 until 4) {
            val ss2 = ss.toMutableList().also { it[i] = it[i].copyOf().also { b -> b[0] = (b[0] + 1).toByte() } }
            assertFalse(base.contentEquals(HybridKem.combine(ss2, ct, fp)))
            val ct2 = ct.toMutableList().also { it[i] = it[i].copyOf().also { b -> b[0] = (b[0] + 1).toByte() } }
            assertFalse(base.contentEquals(HybridKem.combine(ss, ct2, fp)))
        }
        assertFalse(base.contentEquals(HybridKem.combine(ss, ct, Prim.random(32))))
        // Двусмысленная склейка невозможна: перенос байта между частями даёт другой ключ.
        val shifted = listOf(ss[0] + ss[1].copyOf(1), ss[1].copyOfRange(1, 32), ss[2], ss[3])
        assertFalse(base.contentEquals(HybridKem.combine(shifted, ct, fp)))
    }

    @Test fun everyKemRoundTrips() {
        for (k in Kem.entries) {
            val kp = k.generate()
            val pub = k.decodePublic(k.encodePublic(kp.public))
            val priv = k.decodePrivate(k.encodePrivate(kp.private))
            val (ct, ss) = k.encapsulate(pub)
            assertArrayEquals(k.title, ss, k.decapsulate(priv, ct))
        }
    }

    // ---------- Подписи ----------

    @Test fun detachedSignature() {
        val data = "договор №7".toByteArray()
        val sig = Citadel.sign(data, alice)
        assertTrue(Citadel.verify(data, sig, alice.publicKeys))
        assertFalse(Citadel.verify("договор №8".toByteArray(), sig, alice.publicKeys))
        assertFalse(Citadel.verify(data, sig, bob.publicKeys))
    }

    @Test fun everySignatureIsRequired() {
        val data = "x".toByteArray()
        val sig = Citadel.sign(data, alice)
        // Портим каждую из трёх подписей по очереди — проверка должна падать.
        val r = In(sig)
        r.raw(6 + 32 + 1)
        repeat(3) {
            r.u8()
            val len = r.u32().toInt()
            val start = r.position
            r.raw(len)
            val bad = sig.copyOf()
            bad[start + len / 2] = (bad[start + len / 2].toInt() xor 1).toByte()
            assertFalse(Citadel.verify(data, bad, alice.publicKeys))
        }
    }

    // ---------- Пароль ----------

    @Test fun passwordRoundTrip() {
        val pw = "конь батарейка скоба 2026".toCharArray()
        val enc = Citadel.encryptWithPassword(msg, pw, strength = PasswordStrength.TEST)
        assertArrayEquals(msg, Citadel.decryptWithPassword(enc, pw))
        assertFails { Citadel.decryptWithPassword(enc, "неверный".toCharArray()) }
    }

    @Test fun pepperIsRequired() {
        val pw = "пароль".toCharArray()
        val pepper = Prim.random(32)
        val enc = Citadel.encryptWithPassword(msg, pw, pepper, PasswordStrength.TEST)
        assertArrayEquals(msg, Citadel.decryptWithPassword(enc, pw, pepper))
        assertFails { Citadel.decryptWithPassword(enc, pw) }
        assertFails { Citadel.decryptWithPassword(enc, pw, Prim.random(32)) }
    }

    @Test fun argonBombRejected() {
        val enc = Citadel.encryptWithPassword(msg, "p".toCharArray(), strength = PasswordStrength.TEST)
        enc[6] = 0x7F // память ~2 ТиБ в заголовке
        assertFails { Citadel.decryptWithPassword(enc, "p".toCharArray()) }
    }

    // ---------- Ключи ----------

    @Test fun keysSerializeAndStayCompatible() {
        val pub = PublicKeys.decode(alice.publicKeys.encoded)
        assertArrayEquals(alice.publicKeys.fingerprint, pub.fingerprint)
        val sec = SecretKeys.decode(alice.encoded)
        val sealed = Citadel.encrypt(msg, pub)
        assertArrayEquals(msg, Citadel.decrypt(sealed, sec).message)
        assertEquals(16, alice.publicKeys.fingerprintText.split(" ").size)
    }

    @Test fun incompleteKeyRejected() {
        // Ключ без одного компонента (попытка «понизить» защиту) не принимается.
        val enc = alice.publicKeys.encoded
        val r = In(enc)
        r.raw(6)
        r.u8()
        val o = Format.header(Format.PUBLIC_KEY).u8(3)
        r.u8(); r.bytes() // пропускаем X25519
        repeat(3) { o.u8(r.u8()).bytes(r.bytes()) }
        o.u8(r.u8())
        repeat(3) { o.u8(r.u8()).bytes(r.bytes()) }
        assertFails { PublicKeys.decode(o.toByteArray()) }
    }

    @Test fun secretKeyUnderPassword() {
        val pw = "длинная фраза-пароль".toCharArray()
        val stored = Citadel.encryptWithPassword(alice.encoded, pw, strength = PasswordStrength.TEST)
        val restored = SecretKeys.decode(Citadel.decryptWithPassword(stored, pw))
        assertArrayEquals(alice.publicKeys.fingerprint, restored.publicKeys.fingerprint)
    }

    // ---------- Шамир ----------

    @Test fun shamirAnyThresholdSubset() {
        val secret = Prim.random(100)
        val shares = Citadel.split(secret, 3, 5)
        for (a in 0 until 5) for (b in a + 1 until 5) for (c in b + 1 until 5) {
            assertArrayEquals(secret, Citadel.combine(listOf(shares[a], shares[b], shares[c])))
        }
        assertArrayEquals(secret, Citadel.combine(shares))
        assertFails { Citadel.combine(shares.take(2)) }
    }

    @Test fun shamirDetectsTamperingAndMixing() {
        val shares = Citadel.split(Prim.random(32), 2, 3)
        val bad = shares[0].copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertFails { Citadel.combine(listOf(bad, shares[1])) }
        val other = Citadel.split(Prim.random(32), 2, 3)
        assertFails { Citadel.combine(listOf(shares[0], other[1])) }
    }

    @Test fun gf256Field() {
        for (a in 1..255) assertEquals(1, Shamir.mul(a, Shamir.inv(a)))
        assertEquals(0xC1, Shamir.mul(0x57, 0x83)) // пример из FIPS-197
    }

    @Test fun padmeBounds() {
        for (len in listOf(9L, 100L, 1000L, 12345L, 1_000_000L)) {
            val p = Prim.padme(len)
            assertTrue(p >= len)
            assertTrue("перерасход для $len", p - len <= len / 8 + 1)
        }
        val m = Prim.random(77)
        assertArrayEquals(m, Prim.unpad(Prim.pad(m)))
    }
}
