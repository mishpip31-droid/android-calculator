package citadel

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.crypto.params.AsymmetricKeyParameter

/**
 * Открытые ключи: четыре ключа обмена (X25519, ML-KEM-1024, FrodoKEM-1344, Classic McEliece)
 * и три ключа проверки подписи (Ed25519, ML-DSA-87, SLH-DSA-256f). Всегда полный набор —
 * понизить защиту, подсунув ключ без какого-то компонента, нельзя.
 */
class PublicKeys internal constructor(
    internal val kem: Map<Kem, AsymmetricKeyParameter>,
    internal val sig: Map<Sig, AsymmetricKeyParameter>,
) {
    internal val kemPart: ByteArray by lazy {
        val o = Out().u8(kem.size)
        for (k in HybridKem.ALL) o.u8(k.id).bytes(k.encodePublic(kem.getValue(k)))
        o.toByteArray()
    }

    internal val sigPart: ByteArray by lazy { encodeSigPart(sig) }

    /** Двоичное представление (файл .pub). */
    val encoded: ByteArray by lazy { Format.header(Format.PUBLIC_KEY).raw(kemPart).raw(sigPart).toByteArray() }

    /**
     * Отпечаток (32 байта) — от ключей обмена и ключей подписи вместе.
     * Сверяйте его с владельцем ключа по другому каналу (лично, по телефону).
     */
    val fingerprint: ByteArray by lazy { fingerprintOf(Prim.sha3(256, kemPart), sigPart) }

    /** Отпечаток для людей: 16 групп по 4 hex-символа. */
    val fingerprintText: String get() = fingerprintText(fingerprint)

    companion object {
        @JvmStatic
    @Throws(CitadelException::class)
        fun decode(data: ByteArray): PublicKeys {
            val r = Format.open(data, Format.PUBLIC_KEY)
            return read(r).also { r.end() }
        }

        internal fun read(r: In): PublicKeys {
            val kem = LinkedHashMap<Kem, AsymmetricKeyParameter>()
            repeat(r.u8()) {
                val k = Kem.byId(r.u8())
                kem[k] = k.decodePublic(r.bytes())
            }
            val sig = readSigPart(r)
            if (kem.keys != HybridKem.ALL.toSet()) {
                throw CitadelException("Неполный ключ: нужны все 4 механизма обмена и все 3 подписи")
            }
            return PublicKeys(kem, sig)
        }
    }
}

internal fun encodeSigPart(sig: Map<Sig, AsymmetricKeyParameter>): ByteArray {
    val o = Out().u8(sig.size)
    for (s in HybridSig.ALL) o.u8(s.id).bytes(s.encodePublic(sig.getValue(s)))
    return o.toByteArray()
}

internal fun readSigPart(r: In): Map<Sig, AsymmetricKeyParameter> {
    val sig = LinkedHashMap<Sig, AsymmetricKeyParameter>()
    repeat(r.u8()) {
        val s = Sig.byId(r.u8())
        sig[s] = s.decodePublic(r.bytes())
    }
    if (sig.keys != HybridSig.ALL.toSet()) {
        throw CitadelException("Неполный ключ: нужны все 4 механизма обмена и все 3 подписи")
    }
    return sig
}

internal fun fingerprintOf(kemHash: ByteArray, sigPart: ByteArray) =
    Prim.sha3(256, Prim.lp(Prim.utf8("Citadel-v1/fingerprint"), kemHash, Prim.sha3(256, sigPart)))

internal fun fingerprintText(fp: ByteArray) = fp.toHex().chunked(4).joinToString(" ").uppercase()

/**
 * Отправитель подписанного сообщения: его отпечаток и ключи проверки подписи.
 * Сравните отпечаток с известным ключом отправителя (isFrom) или сверьте его лично.
 */
class Signer internal constructor(val fingerprint: ByteArray, internal val sig: Map<Sig, AsymmetricKeyParameter>) {
    val fingerprintText: String get() = fingerprintText(fingerprint)

    /** true, если сообщение подписано именно этим ключом. */
    fun isFrom(keys: PublicKeys) = Prim.ctEquals(fingerprint, keys.fingerprint)
}

/** Секретные ключи. Храните только зашифрованными (Citadel.encryptWithPassword) или разделёнными (Citadel.split). */
class SecretKeys internal constructor(
    val publicKeys: PublicKeys,
    internal val kem: Map<Kem, AsymmetricKeyParameter>,
    internal val sig: Map<Sig, AsymmetricKeyParameter>,
    internal val seed: ByteArray? = null,
) {
    /** Ключи выведены из зерна: их можно сохранить в 32 байта и записать 24 словами. */
    val hasSeed: Boolean get() = seed != null

    /**
     * Компактный секретный ключ: только зерно (32 байта вместо ~1 МБ).
     * При загрузке все ключи выводятся заново (1–3 с). Хранить только под паролем.
     */
    val compactEncoded: ByteArray
        get() = Format.header(Format.SEED_KEY).raw(seed ?: throw CitadelException("Ключи созданы не из зерна")).toByteArray()

    /** 24 слова для записи на бумагу — полная резервная копия всех ключей. */
    @Throws(CitadelException::class)
    fun recoveryWords(): List<String> = Mnemonic.encode(seed ?: throw CitadelException("Ключи созданы не из зерна"))

    /** Полный секретный ключ (~1,1 МБ), не требует повторного вывода. */
    val encoded: ByteArray
        get() {
            val o = Format.header(Format.SECRET_KEY).bytes(publicKeys.encoded)
            o.u8(kem.size)
            for (k in HybridKem.ALL) o.u8(k.id).bytes(k.encodePrivate(kem.getValue(k)))
            o.u8(sig.size)
            for (s in HybridSig.ALL) o.u8(s.id).bytes(s.encodePrivate(sig.getValue(s)))
            return o.toByteArray()
        }

    companion object {
        @JvmStatic
    @Throws(CitadelException::class)
        fun decode(data: ByteArray): SecretKeys {
            if (Format.peekType(data) == Format.SEED_KEY) {
                val sr = Format.open(data, Format.SEED_KEY)
                return Seeds.keysFrom(sr.raw(Seeds.SIZE)).also { sr.end() }
            }
            val r = Format.open(data, Format.SECRET_KEY)
            val pub = PublicKeys.decode(r.bytes())
            val kem = LinkedHashMap<Kem, AsymmetricKeyParameter>()
            repeat(r.u8()) {
                val k = Kem.byId(r.u8())
                kem[k] = k.decodePrivate(r.bytes())
            }
            val sig = LinkedHashMap<Sig, AsymmetricKeyParameter>()
            repeat(r.u8()) {
                val s = Sig.byId(r.u8())
                sig[s] = s.decodePrivate(r.bytes())
            }
            r.end()
            if (kem.keys != HybridKem.ALL.toSet() || sig.keys != HybridSig.ALL.toSet()) {
                throw CitadelException("Неполный секретный ключ")
            }
            return SecretKeys(pub, kem, sig)
        }
    }
}

/** Результат расшифровки. signer — отправитель, если сообщение было подписано (все три подписи проверены). */
class Decrypted(val message: ByteArray, val signer: Signer?)

/** Параметры Argon2id для пароля. */
enum class PasswordStrength(val memoryKiB: Int, val iterations: Int, val parallelism: Int) {
    /** 1 ГиБ памяти, 4 прохода — для компьютеров и серверов. */
    STRONG(1 shl 20, 4, 4),

    /** 256 МиБ, 3 прохода — для телефонов. */
    MOBILE(1 shl 18, 3, 4),

    /** Только для тестов. */
    TEST(1 shl 10, 1, 1),
}

/**
 * Цитадель — гибридная постквантовая система шифрования.
 *
 * Чтобы получить ключ сообщения, нужно сломать одновременно эллиптические кривые,
 * структурные решётки, решётки без структуры и коды Гоппы; чтобы прочитать данные —
 * AES-256 и ChaCha20 с независимыми ключами; чтобы подделать подпись — кривые, решётки
 * и хеш-функции. Подробности — в SPEC.md.
 */
object Citadel {
    /** Верхняя граница памяти Argon2 по умолчанию: 4 ГиБ. */
    const val MAX_ARGON_KIB = 1 shl 22
    private const val MAX_ARGON_T = 64

    /** Создаёт новый набор ключей. Classic McEliece генерируется дольше остальных (до десятков секунд). */
    @JvmStatic
    @Throws(CitadelException::class)
    fun generateKeys(): SecretKeys = Seeds.keysFrom(Prim.random(Seeds.SIZE))

    /** Те же ключи из 32-байтного зерна. */
    @JvmStatic
    @Throws(CitadelException::class)
    fun keysFromSeed(seed: ByteArray): SecretKeys = Seeds.keysFrom(seed)

    /** Восстановить все ключи по 24 словам. */
    @JvmStatic
    @Throws(CitadelException::class)
    fun keysFromWords(words: String): SecretKeys = Seeds.keysFrom(Mnemonic.decode(words))

    // ---------- Медовое шифрование ключа ----------

    /**
     * «Медовый» замок для зерна: при неверном пароле ошибки НЕТ — получается другое,
     * правдоподобное зерно и другие ключи. Перебирающий пароли не видит, когда угадал,
     * а каждая попытка стоит Argon2id + полный вывод ключей.
     * Узнать свой ключ можно только по отпечатку — запомните его начало.
     * Ограничение: если у взломщика есть ваш открытый ключ, он может сравнивать отпечатки.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(CitadelException::class)
    fun honeyLock(keys: SecretKeys, password: CharArray, strength: PasswordStrength = PasswordStrength.STRONG): ByteArray {
        val seed = keys.seed ?: throw CitadelException("Ключи созданы не из зерна")
        val salt = Prim.random(32)
        val header = Format.header(Format.HONEY_SEED)
            .u32(strength.memoryKiB.toLong()).u32(strength.iterations.toLong()).u8(strength.parallelism)
            .raw(salt).toByteArray()
        val mask = honeyMask(password, salt, strength.memoryKiB, strength.iterations, strength.parallelism)
        val body = ByteArray(Seeds.SIZE) { (seed[it].toInt() xor mask[it].toInt()).toByte() }
        mask.fill(0)
        return header + body
    }

    /** Открыть «медовый» замок. Никогда не сообщает о неверном пароле — сверьте отпечаток. */
    @JvmStatic
    @Throws(CitadelException::class)
    @JvmOverloads
    fun honeyUnlock(data: ByteArray, password: CharArray, maxMemoryKiB: Int = MAX_ARGON_KIB): SecretKeys {
        val r = Format.open(data, Format.HONEY_SEED)
        val mem = r.u32()
        val t = r.u32()
        val p = r.u8()
        val salt = r.raw(32)
        val body = r.raw(Seeds.SIZE)
        r.end()
        checkArgon(mem, t, p, maxMemoryKiB)
        val mask = honeyMask(password, salt, mem.toInt(), t.toInt(), p)
        val seed = ByteArray(Seeds.SIZE) { (body[it].toInt() xor mask[it].toInt()).toByte() }
        mask.fill(0)
        return Seeds.keysFrom(seed).also { seed.fill(0) }
    }

    private fun honeyMask(password: CharArray, salt: ByteArray, mem: Int, t: Int, p: Int): ByteArray {
        val k = argon2(password, salt, null, mem, t, p)
        return Prim.dualKdf(k, salt, "honey-seed", Seeds.SIZE).also { k.fill(0) }
    }

    // ---------- Шифрование по открытому ключу ----------

    /**
     * Шифрует сообщение для получателя. Если указан sender, сообщение подписывается
     * тремя подписями; подпись лежит внутри шифра, так что посторонние не видят, кто отправил.
     */
    @JvmStatic
    @Throws(CitadelException::class)
    @JvmOverloads
    fun encrypt(message: ByteArray, recipient: PublicKeys, sender: SecretKeys? = null): ByteArray {
        val secrets = ArrayList<ByteArray>()
        val cts = ArrayList<ByteArray>()
        for (k in HybridKem.ALL) {
            val (ct, ss) = k.encapsulate(recipient.kem.getValue(k))
            cts += ct
            secrets += ss
        }
        val master = HybridKem.combine(secrets, cts, recipient.fingerprint)
        secrets.forEach { it.fill(0) }

        val salt = Prim.random(32)
        val header = Format.header(Format.SEALED).raw(recipient.fingerprint).u8(cts.size)
        HybridKem.ALL.forEachIndexed { i, k -> header.u8(k.id).bytes(cts[i]) }
        header.raw(salt)
        val aad = header.toByteArray()

        val inner = Out()
        if (sender == null) {
            inner.u8(0)
        } else {
            // Только хеш ключей обмена и ключи подписи (~3 КБ), а не весь ключ (~1 МБ):
            // получатель восстановит по ним полный отпечаток отправителя.
            inner.u8(1).raw(Prim.sha3(256, sender.publicKeys.kemPart)).bytes(sender.publicKeys.sigPart)
            val digest = sealedDigest(recipient.fingerprint, message)
            inner.u8(HybridSig.ALL.size)
            for (s in HybridSig.ALL) inner.u8(s.id).bytes(s.sign(sender.sig.getValue(s), digest))
        }
        inner.bytes(message)
        val plain = inner.toByteArray()
        val sealed = Payload.seal(master, salt, aad, plain)
        master.fill(0)
        plain.fill(0)
        return Out().raw(aad).bytes(sealed).toByteArray()
    }

    @JvmStatic
    @Throws(CitadelException::class)
    fun decrypt(data: ByteArray, recipient: SecretKeys): Decrypted {
        val r = Format.open(data, Format.SEALED)
        val fp = r.raw(32)
        if (!Prim.ctEquals(fp, recipient.publicKeys.fingerprint)) {
            throw CitadelException("Сообщение зашифровано для другого ключа")
        }
        val n = r.u8()
        val cts = LinkedHashMap<Kem, ByteArray>()
        repeat(n) {
            val k = Kem.byId(r.u8())
            cts[k] = r.bytes()
        }
        if (cts.keys.toList() != HybridKem.ALL) throw CitadelException("Повреждённые данные: неполный набор шифротекстов")
        val salt = r.raw(32)
        val aad = data.copyOfRange(0, r.position)
        val sealed = r.bytes()
        r.end()

        val secrets = HybridKem.ALL.map { k -> k.decapsulate(recipient.kem.getValue(k), cts.getValue(k)) }
        val master = HybridKem.combine(secrets, HybridKem.ALL.map { cts.getValue(it) }, fp)
        secrets.forEach { it.fill(0) }
        val plain = try {
            Payload.open(master, salt, aad, sealed)
        } finally {
            master.fill(0)
        }

        val ir = In(plain)
        val flags = ir.u8()
        var signer: Signer? = null
        var sigs: Map<Sig, ByteArray> = emptyMap()
        if (flags == 1) {
            val kemHash = ir.raw(32)
            val sigPart = ir.bytes()
            val sigKeys = In(sigPart).let { sr -> readSigPart(sr).also { sr.end() } }
            signer = Signer(fingerprintOf(kemHash, sigPart), sigKeys)
            sigs = readSignatures(ir)
        } else if (flags != 0) {
            throw CitadelException("Повреждённые данные")
        }
        val message = ir.bytes()
        ir.end()
        if (signer != null && !verifyAll(signer.sig, sealedDigest(fp, message), sigs)) {
            throw CitadelException("Подпись отправителя неверна — сообщение подделано")
        }
        return Decrypted(message, signer)
    }

    private fun sealedDigest(recipientFp: ByteArray, message: ByteArray) =
        Prim.sha3(512, Prim.lp(Prim.utf8("Citadel-v1/sealed-signature"), recipientFp, Prim.sha3(512, message)))

    // ---------- Шифрование по паролю ----------

    /**
     * Шифрует по паролю: Argon2id → двойной вывод ключа → каскад AES-256-GCM-SIV + ChaCha20-Poly1305.
     * pepper — дополнительный секрет, хранящийся отдельно (например, в аппаратном хранилище
     * телефона): без него подбор пароля по украденному файлу невозможен.
     */
    @JvmStatic
    @Throws(CitadelException::class)
    @JvmOverloads
    fun encryptWithPassword(
        message: ByteArray,
        password: CharArray,
        pepper: ByteArray? = null,
        strength: PasswordStrength = PasswordStrength.STRONG,
    ): ByteArray {
        val salt = Prim.random(32)
        val aad = Format.header(Format.PASSWORD)
            .u32(strength.memoryKiB.toLong()).u32(strength.iterations.toLong()).u8(strength.parallelism)
            .u8(if (pepper != null) 1 else 0)
            .raw(salt)
            .toByteArray()
        val master = argon2(password, salt, pepper, strength.memoryKiB, strength.iterations, strength.parallelism)
        try {
            return Out().raw(aad).bytes(Payload.seal(master, salt, aad, message)).toByteArray()
        } finally {
            master.fill(0)
        }
    }

    @JvmStatic
    @Throws(CitadelException::class)
    @JvmOverloads
    fun decryptWithPassword(
        data: ByteArray,
        password: CharArray,
        pepper: ByteArray? = null,
        maxMemoryKiB: Int = MAX_ARGON_KIB,
    ): ByteArray {
        val r = Format.open(data, Format.PASSWORD)
        val mem = r.u32()
        val t = r.u32()
        val p = r.u8()
        val pepperUsed = r.u8()
        val salt = r.raw(32)
        val aad = data.copyOfRange(0, r.position)
        val sealed = r.bytes()
        r.end()
        checkArgon(mem, t, p, maxMemoryKiB)
        if (pepperUsed == 1 && pepper == null) throw CitadelException("Файл зашифрован с дополнительным секретом (pepper)")
        if (pepperUsed == 0 && pepper != null) throw CitadelException("Файл зашифрован без дополнительного секрета")
        val master = argon2(password, salt, pepper, mem.toInt(), t.toInt(), p)
        try {
            return Payload.open(master, salt, aad, sealed)
        } catch (e: CitadelException) {
            throw CitadelException("Неверный пароль или файл изменён", e)
        } finally {
            master.fill(0)
        }
    }

    /**
     * Проверка параметров Argon2 из заголовка: подделанный заголовок не должен заставить
     * занять больше памяти, чем разрешено (maxMemoryKiB — например, 256 МиБ на телефоне).
     */
    internal fun checkArgon(mem: Long, t: Long, p: Int, maxMemoryKiB: Int) {
        if (mem !in 8L..MAX_ARGON_KIB.toLong() || t !in 1L..MAX_ARGON_T.toLong() || p !in 1..16) {
            throw CitadelException("Повреждённые данные: недопустимые параметры Argon2")
        }
        if (mem > maxMemoryKiB) {
            throw CitadelException("Файл требует ${mem / 1024} МиБ памяти для пароля — больше разрешённых ${maxMemoryKiB / 1024} МиБ")
        }
    }

    internal fun passwordKey(password: CharArray, salt: ByteArray, pepper: ByteArray?, memKiB: Int, t: Int, p: Int) =
        argon2(password, salt, pepper, memKiB, t, p)

    private fun argon2(password: CharArray, salt: ByteArray, pepper: ByteArray?, memKiB: Int, t: Int, p: Int): ByteArray {
        val pw = String(password).toByteArray(Charsets.UTF_8)
        val b = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(memKiB)
            .withIterations(t)
            .withParallelism(p)
            .withSalt(salt)
        if (pepper != null) b.withSecret(pepper)
        val g = Argon2BytesGenerator()
        g.init(b.build())
        val out = ByteArray(64)
        g.generateBytes(pw, out)
        pw.fill(0)
        return out
    }

    // ---------- Подписи ----------

    /** Отдельная подпись данных (файл .sig): Ed25519 + ML-DSA-87 + SLH-DSA-256f. */
    @JvmStatic
    @Throws(CitadelException::class)
    fun sign(data: ByteArray, signer: SecretKeys): ByteArray = signHash(Prim.sha3(512, data), signer)

    /** Подпись файла любого размера: данные читаются потоком. Подпись та же, что у sign(байты). */
    @JvmStatic
    @Throws(CitadelException::class, java.io.IOException::class)
    fun sign(data: java.io.InputStream, signer: SecretKeys): ByteArray = signHash(CitadelStream.sha3_512(data), signer)

    /** Проверка подписи файла любого размера (поток). */
    @JvmStatic
    @Throws(java.io.IOException::class)
    fun verify(data: java.io.InputStream, signature: ByteArray, signer: PublicKeys): Boolean =
        verifyHash(CitadelStream.sha3_512(data), signature, signer)

    private fun signHash(dataHash: ByteArray, signer: SecretKeys): ByteArray {
        val fp = signer.publicKeys.fingerprint
        val digest = detachedDigest(fp, dataHash)
        val o = Format.header(Format.SIGNATURE).raw(fp).u8(HybridSig.ALL.size)
        for (s in HybridSig.ALL) o.u8(s.id).bytes(s.sign(signer.sig.getValue(s), digest))
        return o.toByteArray()
    }

    /** true, только если ключ совпадает и верны все три подписи. */
    @JvmStatic
    @Throws(CitadelException::class)
    fun verify(data: ByteArray, signature: ByteArray, signer: PublicKeys): Boolean =
        verifyHash(Prim.sha3(512, data), signature, signer)

    private fun verifyHash(dataHash: ByteArray, signature: ByteArray, signer: PublicKeys): Boolean = try {
        val r = Format.open(signature, Format.SIGNATURE)
        val fp = r.raw(32)
        val sigs = readSignatures(r)
        r.end()
        Prim.ctEquals(fp, signer.fingerprint) && verifyAll(signer.sig, detachedDigest(fp, dataHash), sigs)
    } catch (e: CitadelException) {
        false
    }

    private fun detachedDigest(fp: ByteArray, dataHash: ByteArray) =
        Prim.sha3(512, Prim.lp(Prim.utf8("Citadel-v1/detached-signature"), fp, dataHash))

    private fun readSignatures(r: In): Map<Sig, ByteArray> {
        val m = LinkedHashMap<Sig, ByteArray>()
        repeat(r.u8()) {
            val s = Sig.byId(r.u8())
            m[s] = r.bytes()
        }
        return m
    }

    private fun verifyAll(keys: Map<Sig, AsymmetricKeyParameter>, digest: ByteArray, sigs: Map<Sig, ByteArray>): Boolean =
        sigs.keys == HybridSig.ALL.toSet() &&
            HybridSig.ALL.all { s -> s.verify(keys.getValue(s), digest, sigs.getValue(s)) }

    // ---------- Разделение секрета ----------

    /** Делит секрет на shares частей; любые threshold из них восстанавливают его, меньше — не дают ничего. */
    @JvmStatic
    @Throws(CitadelException::class)
    fun split(secret: ByteArray, threshold: Int, shares: Int): List<ByteArray> = Shamir.split(secret, threshold, shares)

    @JvmStatic
    @Throws(CitadelException::class)
    fun combine(shares: List<ByteArray>): ByteArray = Shamir.combine(shares)

    /** Что это за файл. */
    @JvmStatic
    @Throws(CitadelException::class)
    fun describe(data: ByteArray): String = Format.typeName(Format.peekType(data))
}

internal fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
