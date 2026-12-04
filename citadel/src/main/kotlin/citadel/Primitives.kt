package citadel

import java.security.SecureRandom
import org.bouncycastle.crypto.digests.SHA3Digest
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.macs.KMAC
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.modes.GCMSIVBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.util.Arrays as BcArrays

/**
 * Базовые операции. Ничего не изобретается: только стандартные примитивы
 * (SHA-3, SHA-512, KMAC256, HKDF, AES-256-GCM-SIV, ChaCha20-Poly1305) из Bouncy Castle.
 */
internal object Prim {
    val rng = SecureRandom()

    fun random(n: Int) = ByteArray(n).also { rng.nextBytes(it) }

    fun sha3(bits: Int, vararg parts: ByteArray): ByteArray {
        val d = SHA3Digest(bits)
        for (p in parts) d.update(p, 0, p.size)
        return ByteArray(bits / 8).also { d.doFinal(it, 0) }
    }

    /** Однозначная склейка: каждая часть с префиксом длины (никаких двусмысленных стыков). */
    fun lp(vararg parts: ByteArray): ByteArray {
        val o = Out()
        for (p in parts) o.bytes(p)
        return o.toByteArray()
    }

    fun utf8(s: String) = s.toByteArray(Charsets.UTF_8)

    fun kmac256(key: ByteArray, custom: String, data: ByteArray, outLen: Int): ByteArray {
        val m = KMAC(256, utf8(custom))
        m.init(KeyParameter(key))
        m.update(data, 0, data.size)
        return ByteArray(outLen).also { m.doFinal(it, 0, outLen) }
    }

    fun hkdfSha512(ikm: ByteArray, salt: ByteArray, info: ByteArray, outLen: Int): ByteArray {
        val g = HKDFBytesGenerator(SHA512Digest())
        g.init(HKDFParameters(ikm, salt, info))
        return ByteArray(outLen).also { g.generateBytes(it, 0, outLen) }
    }

    /**
     * Двойной вывод ключа: KMAC256 (семейство SHA-3/Keccak) ⊕ HKDF-SHA-512 (семейство SHA-2).
     * Результат остаётся случайным, пока стойко хотя бы одно из двух хеш-семейств.
     */
    fun dualKdf(ikm: ByteArray, salt: ByteArray, label: String, outLen: Int): ByteArray {
        // Ключ KMAC ограничен 255 байтами: длинный материал для этой ветки сжимается SHA3-512
        // (ветка HKDF-SHA-512 получает его целиком). Короткий — без изменений, как в версии 1.0.
        val kmacKey = if (ikm.size <= 255) ikm else sha3(512, lp(utf8("Citadel-v1/kmac-key"), ikm))
        val a = kmac256(kmacKey, "Citadel-v1/KDF/$label", salt, outLen)
        val b = hkdfSha512(ikm, salt, utf8("Citadel-v1/KDF/$label"), outLen)
        for (i in a.indices) a[i] = (a[i].toInt() xor b[i].toInt()).toByte()
        b.fill(0)
        return a
    }

    /** Внутренний слой: AES-256-GCM-SIV (RFC 8452), устойчив к повтору одноразового числа. */
    fun aesGcmSiv(encrypt: Boolean, key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray): ByteArray =
        aead(GCMSIVBlockCipher(AESEngine.newInstance()), encrypt, key, nonce, aad, data)

    /** Внешний слой: ChaCha20-Poly1305 (RFC 8439), другая конструкция (ARX), свой ключ. */
    fun chaCha20Poly1305(encrypt: Boolean, key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray): ByteArray =
        aead(ChaCha20Poly1305(), encrypt, key, nonce, aad, data)

    private fun aead(
        c: org.bouncycastle.crypto.modes.AEADCipher,
        encrypt: Boolean,
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        data: ByteArray,
    ): ByteArray {
        c.init(encrypt, AEADParameters(KeyParameter(key), 128, nonce, aad))
        val out = ByteArray(c.getOutputSize(data.size))
        return try {
            var n = c.processBytes(data, 0, data.size, out, 0)
            n += c.doFinal(out, n)
            if (n == out.size) out else out.copyOf(n)
        } catch (e: org.bouncycastle.crypto.InvalidCipherTextException) {
            throw CitadelException("Не удалось расшифровать: неверный ключ или данные изменены", e)
        }
    }

    fun ctEquals(a: ByteArray, b: ByteArray) = BcArrays.constantTimeAreEqual(a, b)

    /**
     * Padmé (Nikitin и др., 2019): длина округляется так, что утечка о размере
     * не больше O(log log L) бит, а перерасход — не больше ~12%.
     */
    fun padme(len: Long): Long {
        if (len < 2) return len
        val e = 63 - java.lang.Long.numberOfLeadingZeros(len)
        val s = 64 - java.lang.Long.numberOfLeadingZeros(e.toLong())
        val lastBits = e - s
        val mask = (1L shl lastBits) - 1
        return (len + mask) and mask.inv()
    }

    /** [8 байт длины][данные][нули] — общая длина по Padmé. */
    fun pad(msg: ByteArray): ByteArray {
        val total = padme(8L + msg.size)
        if (total > Int.MAX_VALUE - 64) throw CitadelException("Слишком большие данные")
        val out = ByteArray(total.toInt())
        var len = msg.size.toLong()
        for (i in 7 downTo 0) {
            out[i] = (len and 0xFF).toByte()
            len = len shr 8
        }
        System.arraycopy(msg, 0, out, 8, msg.size)
        return out
    }

    fun unpad(padded: ByteArray): ByteArray {
        if (padded.size < 8) throw CitadelException("Повреждённые данные")
        var len = 0L
        for (i in 0 until 8) len = (len shl 8) or (padded[i].toLong() and 0xFF)
        if (len > padded.size - 8) throw CitadelException("Повреждённые данные")
        return padded.copyOfRange(8, 8 + len.toInt())
    }
}

/**
 * Каскадное шифрование данных: AES-256-GCM-SIV внутри, ChaCha20-Poly1305 снаружи,
 * независимые ключи, плюс тег привязки ключа KMAC256 (256 бит) поверх всего.
 */
internal object Payload {
    private const val TAG_LEN = 32

    private class Keys(material: ByteArray) {
        val inner = material.copyOfRange(0, 32)
        val outer = material.copyOfRange(32, 64)
        val commit = material.copyOfRange(64, 96)
        val innerNonce = material.copyOfRange(96, 108)
        val outerNonce = material.copyOfRange(108, 120)

        fun wipe() = listOf(inner, outer, commit).forEach { it.fill(0) }
    }

    private fun keys(master: ByteArray, salt: ByteArray) = Keys(Prim.dualKdf(master, salt, "payload", 120))

    /** Возвращает [шифротекст][тег 32 байта]. aad — заголовок файла (подписывается тегами всех слоёв). */
    fun seal(master: ByteArray, salt: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val k = keys(master, salt)
        try {
            val padded = Prim.pad(plaintext)
            val inner = Prim.aesGcmSiv(true, k.inner, k.innerNonce, aad, padded)
            padded.fill(0)
            val outer = Prim.chaCha20Poly1305(true, k.outer, k.outerNonce, aad, inner)
            val tag = Prim.kmac256(k.commit, "Citadel-v1/commit", Prim.lp(aad, outer), TAG_LEN)
            return outer + tag
        } finally {
            k.wipe()
        }
    }

    fun open(master: ByteArray, salt: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray {
        if (sealed.size < TAG_LEN + 32) throw CitadelException("Повреждённые данные")
        val k = keys(master, salt)
        try {
            val outer = sealed.copyOfRange(0, sealed.size - TAG_LEN)
            val tag = sealed.copyOfRange(sealed.size - TAG_LEN, sealed.size)
            // Сначала тег привязки: шифротекст «подходит» только к одному ключу.
            val expect = Prim.kmac256(k.commit, "Citadel-v1/commit", Prim.lp(aad, outer), TAG_LEN)
            if (!Prim.ctEquals(tag, expect)) {
                throw CitadelException("Не удалось расшифровать: неверный ключ или данные изменены")
            }
            val inner = Prim.chaCha20Poly1305(false, k.outer, k.outerNonce, aad, outer)
            val padded = Prim.aesGcmSiv(false, k.inner, k.innerNonce, aad, inner)
            return Prim.unpad(padded).also { padded.fill(0) }
        } finally {
            k.wipe()
        }
    }
}
