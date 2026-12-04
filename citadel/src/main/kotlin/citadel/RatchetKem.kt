package citadel

import org.bouncycastle.crypto.params.AsymmetricKeyParameter

/**
 * Лёгкий гибридный KEM для частых обменов: X25519 + ML-KEM-1024
 * (открытый ключ ≈1,6 КБ, шифротекст ≈1,6 КБ). Используется в храповике переписки
 * и в предварительных ключах. Секрет — склейка обоих секретов (дальше идёт в двойной KDF).
 */
internal object RatchetKem {
    val KEMS = listOf(Kem.X25519, Kem.ML_KEM_1024)

    /** (открытый, секретный) в собственном формате: bytes(X25519) ‖ bytes(ML-KEM). */
    fun generate(): Pair<ByteArray, ByteArray> {
        val pub = Out()
        val priv = Out()
        for (k in KEMS) {
            val kp = k.generate()
            pub.bytes(k.encodePublic(kp.public))
            priv.bytes(k.encodePrivate(kp.private))
        }
        return pub.toByteArray() to priv.toByteArray()
    }

    fun decodePublic(pub: ByteArray): List<AsymmetricKeyParameter> {
        val r = In(pub)
        return KEMS.map { it.decodePublic(r.bytes()) }.also { r.end() }
    }

    /** (шифротекст, общий секрет). */
    fun encapsulate(peerPub: ByteArray): Pair<ByteArray, ByteArray> {
        val keys = decodePublic(peerPub)
        val ct = Out()
        val ss = ArrayList<ByteArray>()
        KEMS.forEachIndexed { i, k ->
            val (c, s) = k.encapsulate(keys[i])
            ct.bytes(c)
            ss += s
        }
        return ct.toByteArray() to Prim.lp(*ss.toTypedArray()).also { ss.forEach { it.fill(0) } }
    }

    fun decapsulate(priv: ByteArray, ct: ByteArray): ByteArray {
        val pr = In(priv)
        val cr = In(ct)
        val ss = KEMS.map { k -> k.decapsulate(k.decodePrivate(pr.bytes()), cr.bytes()) }
        pr.end()
        cr.end()
        return Prim.lp(*ss.toTypedArray()).also { ss.forEach { it.fill(0) } }
    }
}
