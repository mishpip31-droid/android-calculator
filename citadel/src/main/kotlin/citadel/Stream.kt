package citadel

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import org.bouncycastle.crypto.digests.SHA3Digest

/**
 * Потоковое шифрование файлов любого размера при постоянном расходе памяти (схема STREAM).
 *
 * Файл режется на части по 1 МиБ; каждая часть шифруется каскадом AES-256-GCM-SIV +
 * ChaCha20-Poly1305 с независимыми ключами. В одноразовое число каждой части вшиты её номер
 * и признак «последняя»: переставить, выкинуть, повторить или отрезать часть незаметно нельзя.
 * Длина файла скрыта (Padmé), настоящая длина — внутри первой зашифрованной части.
 *
 * Расшифровка выдаёт только проверенные части. Если поток оборвался или изменён — бросается
 * CitadelException; уже записанный вывод тогда нужно выбросить (консольная программа пишет во
 * временный файл и переименовывает его только при успехе).
 */
object CitadelStream {
    const val CHUNK = 1 shl 20
    private const val MAX_FIELD = 4 shl 20

    // ---------- По открытому ключу ----------

    /** Шифрует поток длиной length байт для получателя. */
    @JvmStatic
    @Throws(CitadelException::class, java.io.IOException::class)
    fun encrypt(input: InputStream, length: Long, output: OutputStream, recipient: PublicKeys) {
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
        val h = Format.header(Format.STREAM_SEALED).raw(recipient.fingerprint).u8(cts.size)
        HybridKem.ALL.forEachIndexed { i, k -> h.u8(k.id).bytes(cts[i]) }
        h.raw(salt).u32(CHUNK.toLong())
        try {
            writeBody(h.toByteArray(), master, salt, input, length, output)
        } finally {
            master.fill(0)
        }
    }

    /** Расшифровывает поток; возвращает число байт данных. */
    @JvmStatic
    @Throws(CitadelException::class, java.io.IOException::class)
    fun decrypt(input: InputStream, output: OutputStream, recipient: SecretKeys): Long {
        val hr = HeaderReader(input, Format.STREAM_SEALED)
        val fp = hr.raw(32)
        if (!Prim.ctEquals(fp, recipient.publicKeys.fingerprint)) throw CitadelException("Файл зашифрован для другого ключа")
        val n = hr.u8()
        val cts = LinkedHashMap<Kem, ByteArray>()
        repeat(n) {
            val k = Kem.byId(hr.u8())
            cts[k] = hr.bytes()
        }
        if (cts.keys.toList() != HybridKem.ALL) throw CitadelException("Повреждённые данные")
        val salt = hr.raw(32)
        val chunk = hr.u32()
        val secrets = HybridKem.ALL.map { k -> k.decapsulate(recipient.kem.getValue(k), cts.getValue(k)) }
        val master = HybridKem.combine(secrets, HybridKem.ALL.map { cts.getValue(it) }, fp)
        secrets.forEach { it.fill(0) }
        try {
            return readBody(hr.header(), master, salt, chunk, input, output)
        } finally {
            master.fill(0)
        }
    }

    // ---------- По паролю ----------

    @JvmStatic
    @JvmOverloads
    @Throws(CitadelException::class, java.io.IOException::class)
    fun encryptWithPassword(
        input: InputStream,
        length: Long,
        output: OutputStream,
        password: CharArray,
        pepper: ByteArray? = null,
        strength: PasswordStrength = PasswordStrength.STRONG,
    ) {
        val salt = Prim.random(32)
        val header = Format.header(Format.STREAM_PASSWORD)
            .u32(strength.memoryKiB.toLong()).u32(strength.iterations.toLong()).u8(strength.parallelism)
            .u8(if (pepper != null) 1 else 0).raw(salt).u32(CHUNK.toLong())
            .toByteArray()
        val master = Citadel.passwordKey(password, salt, pepper, strength.memoryKiB, strength.iterations, strength.parallelism)
        try {
            writeBody(header, master, salt, input, length, output)
        } finally {
            master.fill(0)
        }
    }

    @JvmStatic
    @JvmOverloads
    @Throws(CitadelException::class, java.io.IOException::class)
    fun decryptWithPassword(
        input: InputStream,
        output: OutputStream,
        password: CharArray,
        pepper: ByteArray? = null,
        maxMemoryKiB: Int = Citadel.MAX_ARGON_KIB,
    ): Long {
        val hr = HeaderReader(input, Format.STREAM_PASSWORD)
        val mem = hr.u32()
        val t = hr.u32()
        val p = hr.u8()
        val pepperUsed = hr.u8()
        val salt = hr.raw(32)
        val chunk = hr.u32()
        Citadel.checkArgon(mem, t, p, maxMemoryKiB)
        if (pepperUsed == 1 && pepper == null) throw CitadelException("Файл зашифрован с дополнительным секретом (pepper)")
        if (pepperUsed == 0 && pepper != null) throw CitadelException("Файл зашифрован без дополнительного секрета")
        val master = Citadel.passwordKey(password, salt, pepper, mem.toInt(), t.toInt(), p)
        try {
            return readBody(hr.header(), master, salt, chunk, input, output)
        } catch (e: CitadelException) {
            throw CitadelException("Неверный пароль или файл изменён", e)
        } finally {
            master.fill(0)
        }
    }

    // ---------- Подпись потока ----------

    /** SHA3-512 потока — то же значение, что Prim.sha3(512, данные) у подписи в памяти. */
    internal fun sha3_512(input: InputStream): ByteArray {
        val d = SHA3Digest(512)
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            d.update(buf, 0, n)
        }
        return ByteArray(64).also { d.doFinal(it, 0) }
    }

    // ---------- Тело потока ----------

    private class StreamKeys(master: ByteArray, salt: ByteArray) {
        private val m = Prim.dualKdf(master, salt, "stream", 32 + 32 + 32 + 7 + 7)
        val inner = m.copyOfRange(0, 32)
        val outer = m.copyOfRange(32, 64)
        val commit = m.copyOfRange(64, 96)
        val innerPrefix = m.copyOfRange(96, 103)
        val outerPrefix = m.copyOfRange(103, 110)

        fun wipe() = listOf(m, inner, outer, commit).forEach { it.fill(0) }

        fun nonce(prefix: ByteArray, index: Long, last: Boolean): ByteArray {
            if (index > 0xFFFF_FFFFL) throw CitadelException("Слишком большой файл")
            val n = prefix.copyOf(12)
            n[7] = (index ushr 24).toByte()
            n[8] = (index ushr 16).toByte()
            n[9] = (index ushr 8).toByte()
            n[10] = index.toByte()
            n[11] = if (last) 1 else 0
            return n
        }
    }

    /**
     * Открытый текст потока: [u64 длина][данные][нули до Padmé], нарезанный на части по CHUNK.
     * После заголовка — тег привязки ключа (KMAC256 от заголовка), затем части: u32 длина ‖ шифротекст.
     */
    private fun writeBody(header: ByteArray, master: ByteArray, salt: ByteArray, input: InputStream, length: Long, output: OutputStream) {
        require(length >= 0)
        val keys = StreamKeys(master, salt)
        try {
            output.write(header)
            output.write(Prim.kmac256(keys.commit, "Citadel-v1/stream-commit", header, 32))
            val aad = Prim.sha3(512, header)
            val total = Prim.padme(8 + length)
            val source = PaddedSource(input, length, total)
            var index = 0L
            var remaining = total
            val buf = ByteArray(CHUNK)
            while (true) {
                val size = minOf(CHUNK.toLong(), remaining).toInt()
                source.readFully(buf, size)
                remaining -= size
                val last = remaining == 0L
                val plain = if (size == CHUNK) buf else buf.copyOf(size)
                val inner = Prim.aesGcmSiv(true, keys.inner, keys.nonce(keys.innerPrefix, index, last), aad, plain)
                val outer = Prim.chaCha20Poly1305(true, keys.outer, keys.nonce(keys.outerPrefix, index, last), aad, inner)
                output.write(Out().bytes(outer).toByteArray())
                index++
                if (last) break
            }
            buf.fill(0)
            output.flush()
        } finally {
            keys.wipe()
        }
    }

    private fun readBody(header: ByteArray, master: ByteArray, salt: ByteArray, chunk: Long, input: InputStream, output: OutputStream): Long {
        if (chunk != CHUNK.toLong()) throw CitadelException("Неподдерживаемый размер части: $chunk")
        val keys = StreamKeys(master, salt)
        try {
            val tag = readExact(input, 32)
            if (!Prim.ctEquals(tag, Prim.kmac256(keys.commit, "Citadel-v1/stream-commit", header, 32))) {
                throw CitadelException("Не удалось расшифровать: неверный ключ или заголовок изменён")
            }
            val aad = Prim.sha3(512, header)
            var index = 0L
            var dataLeft = -1L // станет известна после первой части
            var written = 0L
            while (true) {
                val lenBytes = readExactOrNull(input, 4)
                    ?: throw CitadelException("Файл обрезан: нет последней части")
                val len = ((lenBytes[0].toLong() and 0xFF) shl 24) or ((lenBytes[1].toLong() and 0xFF) shl 16) or
                    ((lenBytes[2].toLong() and 0xFF) shl 8) or (lenBytes[3].toLong() and 0xFF)
                if (len < 32 || len > CHUNK + 32) throw CitadelException("Повреждённые данные")
                val ct = readExact(input, len.toInt())
                // Сначала пробуем как обычную часть, затем как последнюю (признак вшит в одноразовое число).
                val (plain, last) = openChunk(keys, aad, index, ct)
                if (!last && plain.size != CHUNK) throw CitadelException("Повреждённые данные")
                var off = 0
                if (index == 0L) {
                    if (plain.size < 8) throw CitadelException("Повреждённые данные")
                    dataLeft = 0
                    for (i in 0 until 8) dataLeft = (dataLeft shl 8) or (plain[i].toLong() and 0xFF)
                    if (dataLeft < 0) throw CitadelException("Повреждённые данные")
                    off = 8
                }
                val take = minOf(dataLeft, (plain.size - off).toLong()).toInt()
                if (take > 0) output.write(plain, off, take)
                written += take
                dataLeft -= take
                plain.fill(0)
                index++
                if (last) {
                    if (dataLeft != 0L) throw CitadelException("Файл обрезан")
                    if (input.read() != -1) throw CitadelException("Лишние данные после последней части")
                    output.flush()
                    return written
                }
            }
        } finally {
            keys.wipe()
        }
    }

    private fun openChunk(keys: StreamKeys, aad: ByteArray, index: Long, ct: ByteArray): Pair<ByteArray, Boolean> {
        for (last in listOf(false, true)) {
            try {
                val inner = Prim.chaCha20Poly1305(false, keys.outer, keys.nonce(keys.outerPrefix, index, last), aad, ct)
                val plain = Prim.aesGcmSiv(false, keys.inner, keys.nonce(keys.innerPrefix, index, last), aad, inner)
                return plain to last
            } catch (e: CitadelException) {
                // пробуем другой признак
            }
        }
        throw CitadelException("Часть №${index + 1} изменена, переставлена или не на своём месте")
    }

    /** Данные, затем нули до total, с u64 длиной в начале. */
    private class PaddedSource(private val input: InputStream, private val length: Long, total: Long) {
        private val prefix = ByteArray(8).also { var v = length; for (i in 7 downTo 0) { it[i] = v.toByte(); v = v ushr 8 } }
        private var pos = 0L
        private var dataRead = 0L

        fun readFully(buf: ByteArray, size: Int) {
            var off = 0
            while (off < size) {
                when {
                    pos < 8 -> {
                        buf[off++] = prefix[pos.toInt()]
                        pos++
                    }
                    dataRead < length -> {
                        val want = minOf((size - off).toLong(), length - dataRead).toInt()
                        val n = input.read(buf, off, want)
                        if (n < 0) throw CitadelException("Данных меньше, чем указано: $dataRead из $length")
                        off += n
                        dataRead += n
                        pos += n
                    }
                    else -> {
                        buf.fill(0, off, size)
                        pos += size - off
                        off = size
                    }
                }
            }
        }
    }

    /** Читает заголовок потока по полям и запоминает его байты (для тега и AAD). */
    private class HeaderReader(private val input: InputStream, type: Int) {
        private val buf = java.io.ByteArrayOutputStream()

        init {
            val start = raw(6)
            Format.open(start, type) // проверит «CTDL», версию и тип
        }

        fun raw(n: Int): ByteArray = readExact(input, n).also { buf.write(it) }
        fun u8(): Int = raw(1)[0].toInt() and 0xFF
        fun u32(): Long = raw(4).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
        fun bytes(): ByteArray {
            val n = u32()
            if (n > MAX_FIELD) throw CitadelException("Повреждённые данные: слишком длинное поле")
            return raw(n.toInt())
        }
        fun header(): ByteArray = buf.toByteArray()
    }

    private fun readExact(input: InputStream, n: Int): ByteArray =
        readExactOrNull(input, n) ?: throw CitadelException("Файл обрывается")

    private fun readExactOrNull(input: InputStream, n: Int): ByteArray? {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = try {
                input.read(out, off, n - off)
            } catch (e: EOFException) {
                -1
            }
            if (r < 0) {
                if (off == 0) return null
                throw CitadelException("Файл обрывается")
            }
            off += r
        }
        return out
    }
}
