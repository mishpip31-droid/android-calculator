package citadel

/**
 * Разделение секрета Шамира над полем GF(2⁸) (многочлен AES, x⁸+x⁴+x³+x+1).
 * Любые k частей из n восстанавливают секрет; k−1 частей не дают о нём никакой информации
 * (информационно-теоретическая стойкость — против любого компьютера, в том числе квантового).
 */
internal object Shamir {
    private const val CHECK_LEN = 16

    /** Умножение в GF(2⁸) без ветвлений по секретным данным. */
    fun mul(a: Int, b: Int): Int {
        var x = a
        var y = b
        var r = 0
        repeat(8) {
            r = r xor (-(y and 1) and x)
            val hi = -((x shr 7) and 1)
            x = ((x shl 1) xor (hi and 0x11B)) and 0xFF
            y = y shr 1
        }
        return r
    }

    /** Обратный элемент: a²⁵⁴. */
    fun inv(a: Int): Int {
        require(a != 0)
        var result = 1
        var base = a
        var e = 254
        while (e > 0) {
            if (e and 1 == 1) result = mul(result, base)
            base = mul(base, base)
            e = e shr 1
        }
        return result
    }

    private fun check(setId: ByteArray, secret: ByteArray) =
        Prim.sha3(256, Prim.lp(Prim.utf8("Citadel-v1/share-check"), setId, secret)).copyOf(CHECK_LEN)

    fun split(secret: ByteArray, k: Int, n: Int): List<ByteArray> {
        if (k !in 2..255 || n !in k..255) throw CitadelException("Нужно 2 ≤ порог ≤ число частей ≤ 255")
        val setId = Prim.random(16)
        val data = secret + check(setId, secret)
        // coeffs[j][i] — j-й коэффициент многочлена для i-го байта; свободный член — сам байт.
        val coeffs = Array(k) { j -> if (j == 0) data.copyOf() else Prim.random(data.size) }
        val shares = (1..n).map { x ->
            val y = ByteArray(data.size)
            for (i in data.indices) {
                // Схема Горнера: значение многочлена в точке x.
                var acc = 0
                for (j in k - 1 downTo 0) acc = mul(acc, x) xor (coeffs[j][i].toInt() and 0xFF)
                y[i] = acc.toByte()
            }
            Format.header(Format.SHARE).raw(setId).u8(k).u8(n).u8(x).bytes(y).toByteArray()
        }
        coeffs.forEach { it.fill(0) }
        data.fill(0)
        return shares
    }

    fun combine(shareFiles: List<ByteArray>): ByteArray {
        class S(val setId: ByteArray, val k: Int, val x: Int, val y: ByteArray)
        val shares = shareFiles.map { f ->
            val r = Format.open(f, Format.SHARE)
            val setId = r.raw(16)
            val k = r.u8()
            r.u8() // n — справочно
            val x = r.u8()
            val y = r.bytes()
            r.end()
            S(setId, k, x, y)
        }
        if (shares.isEmpty()) throw CitadelException("Нет частей")
        val first = shares[0]
        if (shares.any { !it.setId.contentEquals(first.setId) || it.k != first.k || it.y.size != first.y.size }) {
            throw CitadelException("Части от разных наборов")
        }
        val unique = shares.distinctBy { it.x }
        if (unique.any { it.x == 0 }) throw CitadelException("Повреждённая часть")
        if (unique.size < first.k) throw CitadelException("Нужно не меньше ${first.k} разных частей, есть ${unique.size}")
        val used = unique.take(first.k)

        // Интерполяция Лагранжа в точке 0.
        val out = ByteArray(first.y.size)
        for (i in out.indices) {
            var acc = 0
            for (a in used) {
                var num = 1
                var den = 1
                for (b in used) {
                    if (a === b) continue
                    num = mul(num, b.x)
                    den = mul(den, b.x xor a.x)
                }
                acc = acc xor mul(a.y[i].toInt() and 0xFF, mul(num, inv(den)))
            }
            out[i] = acc.toByte()
        }
        val secret = out.copyOf(out.size - CHECK_LEN)
        val chk = out.copyOfRange(out.size - CHECK_LEN, out.size)
        if (!Prim.ctEquals(chk, check(first.setId, secret))) {
            throw CitadelException("Части не сходятся: одна из них повреждена или подменена")
        }
        return secret
    }
}
