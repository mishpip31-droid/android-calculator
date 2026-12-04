package citadel

import java.io.ByteArrayOutputStream

/** Любая ошибка Цитадели: повреждённые данные, неверный ключ или пароль, неверная подпись. */
class CitadelException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Двоичная запись: целые big-endian, массивы с префиксом длины (однозначная разметка). */
internal class Out {
    private val buf = ByteArrayOutputStream()

    fun u8(v: Int) = apply { require(v in 0..255); buf.write(v) }

    fun u32(v: Long) = apply {
        require(v in 0..0xFFFF_FFFFL)
        for (s in 24 downTo 0 step 8) buf.write(((v shr s) and 0xFF).toInt())
    }

    fun raw(b: ByteArray) = apply { buf.write(b) }

    fun bytes(b: ByteArray) = apply { u32(b.size.toLong()).raw(b) }

    fun toByteArray(): ByteArray = buf.toByteArray()
}

/** Двоичное чтение со строгой проверкой границ: испорченный файл даёт CitadelException, а не сбой. */
internal class In(private val d: ByteArray, private var p: Int = 0) {
    val position get() = p
    val remaining get() = d.size - p

    fun u8(): Int {
        need(1)
        return d[p++].toInt() and 0xFF
    }

    fun u32(): Long {
        need(4)
        var v = 0L
        repeat(4) { v = (v shl 8) or (d[p++].toLong() and 0xFF) }
        return v
    }

    fun raw(n: Int): ByteArray {
        need(n)
        return d.copyOfRange(p, p + n).also { p += n }
    }

    fun bytes(): ByteArray {
        val n = u32()
        if (n > remaining) throw CitadelException("Повреждённые данные: длина поля больше файла")
        return raw(n.toInt())
    }

    fun end() {
        if (p != d.size) throw CitadelException("Повреждённые данные: лишние байты в конце")
    }

    private fun need(n: Int) {
        if (n < 0 || n > remaining) throw CitadelException("Повреждённые данные: файл обрывается")
    }
}

/** Заголовок любого объекта Цитадели: «CTDL», версия, тип. */
internal object Format {
    val MAGIC = byteArrayOf('C'.code.toByte(), 'T'.code.toByte(), 'D'.code.toByte(), 'L'.code.toByte())
    const val VERSION = 1

    const val SEALED = 1
    const val PASSWORD = 2
    const val SIGNATURE = 3
    const val STREAM_SEALED = 4
    const val STREAM_PASSWORD = 5
    const val PUBLIC_KEY = 10
    const val SECRET_KEY = 11
    const val SEED_KEY = 12
    const val HONEY_SEED = 13
    const val SHARE = 20
    const val SESSION_INIT = 30
    const val SESSION_MESSAGE = 31
    const val SESSION_STATE = 32
    const val PREKEY_BUNDLE = 33
    const val PREKEY_STORE = 34

    fun header(type: Int): Out = Out().raw(MAGIC).u8(VERSION).u8(type)

    /** Читает заголовок и проверяет тип. */
    fun open(data: ByteArray, type: Int): In {
        val r = In(data)
        val t = peekType(data)
        if (t != type) throw CitadelException("Это ${typeName(t)}, а ожидается ${typeName(type)}")
        r.raw(6)
        return r
    }

    fun peekType(data: ByteArray): Int {
        if (data.size < 6 || !data.copyOfRange(0, 4).contentEquals(MAGIC)) {
            throw CitadelException("Это не файл Цитадели")
        }
        val v = data[4].toInt() and 0xFF
        if (v != VERSION) throw CitadelException("Неподдерживаемая версия формата: $v")
        return data[5].toInt() and 0xFF
    }

    fun typeName(t: Int) = when (t) {
        SEALED -> "зашифрованное сообщение (по открытому ключу)"
        PASSWORD -> "зашифрованное сообщение (по паролю)"
        SIGNATURE -> "подпись"
        STREAM_SEALED -> "зашифрованный файл (по открытому ключу, потоковый)"
        STREAM_PASSWORD -> "зашифрованный файл (по паролю, потоковый)"
        PUBLIC_KEY -> "открытый ключ"
        SECRET_KEY -> "секретный ключ"
        SEED_KEY -> "секретный ключ (зерно)"
        HONEY_SEED -> "секретный ключ под медовым замком"
        SHARE -> "часть ключа (Шамир)"
        SESSION_INIT -> "первое сообщение переписки"
        SESSION_MESSAGE -> "сообщение переписки"
        SESSION_STATE -> "состояние переписки (секретно!)"
        PREKEY_BUNDLE -> "набор предварительных ключей"
        PREKEY_STORE -> "хранилище предварительных ключей (секретно!)"
        else -> "неизвестный тип $t"
    }
}
