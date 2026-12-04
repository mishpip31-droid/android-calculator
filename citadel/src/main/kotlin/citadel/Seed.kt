package citadel

import java.security.SecureRandom
import org.bouncycastle.crypto.digests.SHAKEDigest
import org.bouncycastle.crypto.params.AsymmetricKeyParameter

/**
 * Детерминированный генератор: поток SHAKE256 от секретного зерна.
 * Нужен, чтобы все семь ключей однозначно получались из одного 32-байтного зерна.
 */
internal class DeterministicRandom(seed: ByteArray) : SecureRandom() {
    private var shake: SHAKEDigest? = SHAKEDigest(256).apply { update(seed, 0, seed.size) }

    override fun nextBytes(bytes: ByteArray) {
        val s = shake ?: return super.nextBytes(bytes)
        s.doOutput(bytes, 0, bytes.size)
    }

    override fun generateSeed(numBytes: Int) = ByteArray(numBytes).also { nextBytes(it) }

    // Вызывается и из конструктора SecureRandom (когда shake ещё null) — игнорируем.
    override fun setSeed(seed: ByteArray?) {}
    override fun setSeed(seed: Long) {}
}

/** Зерно и всё, что из него получается. */
internal object Seeds {
    const val SIZE = 32

    /** Все семь ключевых пар из одного зерна: у каждой — свой независимый поток. */
    fun keysFrom(seed: ByteArray): SecretKeys {
        if (seed.size != SIZE) throw CitadelException("Зерно должно быть $SIZE байта")
        fun rnd(label: String) = DeterministicRandom(Prim.dualKdf(seed, Prim.utf8("Citadel-v1/keygen"), label, 64))
        val kemPub = LinkedHashMap<Kem, AsymmetricKeyParameter>()
        val kemPriv = LinkedHashMap<Kem, AsymmetricKeyParameter>()
        for (k in HybridKem.ALL) {
            val kp = k.generate(rnd("kem-${k.id}"))
            kemPub[k] = kp.public
            kemPriv[k] = kp.private
        }
        val sigPub = LinkedHashMap<Sig, AsymmetricKeyParameter>()
        val sigPriv = LinkedHashMap<Sig, AsymmetricKeyParameter>()
        for (s in HybridSig.ALL) {
            val kp = s.generate(rnd("sig-${s.id}"))
            sigPub[s] = kp.public
            sigPriv[s] = kp.private
        }
        return SecretKeys(PublicKeys(kemPub, sigPub), kemPriv, sigPriv, seed.copyOf())
    }
}

/**
 * 24 слова в формате BIP39 (официальный английский словарь из 2048 слов):
 * 256 бит зерна + 8 бит контрольной суммы. Слова можно записать на бумагу —
 * это полная резервная копия всех ключей.
 */
object Mnemonic {
    private const val WORDLIST_SHA256 = "2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda"

    private val words: List<String> by lazy {
        val bytes = Mnemonic::class.java.getResourceAsStream("/citadel/bip39-english.txt")?.readBytes()
            ?: throw IllegalStateException("Нет словаря BIP39")
        check(java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHex() == WORDLIST_SHA256) {
            "Словарь BIP39 повреждён"
        }
        String(bytes, Charsets.UTF_8).lines().map { it.trim() }.filter { it.isNotEmpty() }
            .also { check(it.size == 2048) }
    }

    private val index: Map<String, Int> by lazy { words.withIndex().associate { it.value to it.index } }

    @JvmStatic
    fun encode(seed: ByteArray): List<String> {
        require(seed.size == 32) { "Нужно 32 байта" }
        val check = java.security.MessageDigest.getInstance("SHA-256").digest(seed)[0]
        val bits = (seed + check).toBits() // 264 бита
        return (0 until 24).map { i -> words[bitsToInt(bits, i * 11, 11)] }
    }

    @JvmStatic
    @Throws(CitadelException::class)
    fun decode(phrase: List<String>): ByteArray {
        val ws = phrase.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (ws.size != 24) throw CitadelException("Нужно ровно 24 слова, а их ${ws.size}")
        val bits = BooleanArray(264)
        ws.forEachIndexed { i, w ->
            val idx = index[w] ?: suggestion(w)?.let {
                throw CitadelException("Слово №${i + 1} «$w» не из словаря. Может быть, «$it»?")
            } ?: throw CitadelException("Слово №${i + 1} «$w» не из словаря")
            for (b in 0 until 11) bits[i * 11 + b] = (idx shr (10 - b)) and 1 == 1
        }
        val all = bitsToBytes(bits)
        val seed = all.copyOf(32)
        val check = java.security.MessageDigest.getInstance("SHA-256").digest(seed)[0]
        if (check != all[32]) throw CitadelException("Контрольная сумма не сходится: ошибка в словах или их порядке")
        return seed
    }

    @JvmStatic
    @Throws(CitadelException::class)
    fun decode(phrase: String): ByteArray = decode(phrase.split(Regex("[\\s,;]+")))

    /** В BIP39 слово однозначно определяется первыми четырьмя буквами. */
    private fun suggestion(w: String): String? =
        if (w.length >= 4) words.firstOrNull { it.startsWith(w.take(4)) } else null

    private fun ByteArray.toBits(): BooleanArray {
        val out = BooleanArray(size * 8)
        for (i in indices) for (b in 0 until 8) out[i * 8 + b] = (this[i].toInt() shr (7 - b)) and 1 == 1
        return out
    }

    private fun bitsToInt(bits: BooleanArray, from: Int, n: Int): Int {
        var v = 0
        for (i in 0 until n) v = (v shl 1) or if (bits[from + i]) 1 else 0
        return v
    }

    private fun bitsToBytes(bits: BooleanArray): ByteArray =
        ByteArray(bits.size / 8) { i -> bitsToInt(bits, i * 8, 8).toByte() }
}
