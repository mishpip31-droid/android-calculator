package citadel

/**
 * Предварительные ключи (как PQXDH в Signal): дают прямую секретность уже первому сообщению.
 *
 * Получатель заранее публикует [PrekeyBundle] — подписанный тремя подписями набор из одного
 * «подписанного» ключа (меняется время от времени) и пачки одноразовых ключей
 * (X25519 + ML-KEM-1024). Секреты хранятся в [PrekeyStore]; одноразовый ключ удаляется сразу
 * после использования — после этого первое сообщение не прочитать даже с украденным
 * постоянным ключом получателя.
 */
class PrekeyBundle internal constructor(
    val ownerFingerprint: ByteArray,
    internal val signedId: ByteArray,
    internal val signedPub: ByteArray,
    internal val oneTime: List<Pair<ByteArray, ByteArray>>,
    private val body: ByteArray,
    private val signatures: Map<Sig, ByteArray>,
) {
    /** Сколько одноразовых ключей в наборе. */
    val oneTimeCount: Int get() = oneTime.size

    /** Файл набора (можно публиковать). */
    val encoded: ByteArray
        get() {
            val o = Out().raw(body).u8(signatures.size)
            for (s in HybridSig.ALL) o.u8(s.id).bytes(signatures.getValue(s))
            return o.toByteArray()
        }

    /** true, если набор подписан именно этим ключом (все три подписи). */
    fun isSignedBy(owner: PublicKeys): Boolean =
        Prim.ctEquals(ownerFingerprint, owner.fingerprint) &&
            signatures.keys == HybridSig.ALL.toSet() &&
            HybridSig.ALL.all { s -> s.verify(owner.sig.getValue(s), digest(body), signatures.getValue(s)) }

    companion object {
        internal fun digest(body: ByteArray) = Prim.sha3(512, Prim.lp(Prim.utf8("Citadel-v1/prekey-bundle"), body))

        @JvmStatic
        @Throws(CitadelException::class)
        fun decode(data: ByteArray): PrekeyBundle {
            val r = Format.open(data, Format.PREKEY_BUNDLE)
            val fp = r.raw(32)
            val sid = r.raw(16)
            val spub = r.bytes()
            val n = r.u32()
            if (n > 10_000) throw CitadelException("Повреждённый набор ключей")
            val ot = List(n.toInt()) { r.raw(16) to r.bytes() }
            val body = data.copyOfRange(0, r.position)
            val sigs = LinkedHashMap<Sig, ByteArray>()
            repeat(r.u8()) {
                val s = Sig.byId(r.u8())
                sigs[s] = r.bytes()
            }
            r.end()
            RatchetKem.decodePublic(spub)
            ot.forEach { RatchetKem.decodePublic(it.second) }
            return PrekeyBundle(fp, sid, spub, ot, body, sigs)
        }
    }
}

/** Секретная часть предварительных ключей. Сохраняйте [encoded] только зашифрованным и после каждого accept. */
class PrekeyStore private constructor(
    val ownerFingerprint: ByteArray,
    private var signed: Entry,
    private var previousSigned: Entry?,
    private val oneTime: LinkedHashMap<String, Entry>,
) {
    private class Entry(val id: ByteArray, val pub: ByteArray, val priv: ByteArray)

    /** Осталось неиспользованных одноразовых ключей. */
    val oneTimeLeft: Int get() = oneTime.size

    /** Публичный набор, подписанный владельцем (все одноразовые ключи, что остались). */
    @Throws(CitadelException::class)
    fun bundle(owner: SecretKeys): PrekeyBundle {
        if (!Prim.ctEquals(owner.publicKeys.fingerprint, ownerFingerprint)) throw CitadelException("Чужое хранилище ключей")
        val o = Format.header(Format.PREKEY_BUNDLE).raw(ownerFingerprint).raw(signed.id).bytes(signed.pub)
        o.u32(oneTime.size.toLong())
        for (e in oneTime.values) o.raw(e.id).bytes(e.pub)
        val body = o.toByteArray()
        val d = PrekeyBundle.digest(body)
        val sigs = LinkedHashMap<Sig, ByteArray>()
        for (s in HybridSig.ALL) sigs[s] = s.sign(owner.sig.getValue(s), d)
        return PrekeyBundle.decode(Out().raw(body).u8(sigs.size).also { out ->
            for (s in HybridSig.ALL) out.u8(s.id).bytes(sigs.getValue(s))
        }.toByteArray())
    }

    /** Новый подписанный ключ (старый живёт до следующей смены — для сообщений «в пути»). */
    fun rotateSigned() {
        previousSigned?.priv?.fill(0)
        previousSigned = signed
        signed = newEntry()
    }

    /** Добавить одноразовых ключей. */
    fun addOneTime(count: Int) {
        require(count in 1..1000)
        repeat(count) { newEntry().let { oneTime[it.id.toHex()] = it } }
    }

    internal fun signedSecret(id: ByteArray): ByteArray? = when {
        Prim.ctEquals(id, signed.id) -> signed.priv
        previousSigned?.let { Prim.ctEquals(id, it.id) } == true -> previousSigned!!.priv
        else -> null
    }

    internal fun oneTimeSecret(id: ByteArray): ByteArray? = oneTime[id.toHex()]?.priv

    /** Уничтожить одноразовый ключ после использования. */
    internal fun consume(id: ByteArray) {
        oneTime.remove(id.toHex())?.priv?.fill(0)
    }

    val encoded: ByteArray
        get() {
            val o = Format.header(Format.PREKEY_STORE).raw(ownerFingerprint)
            fun put(e: Entry) = o.raw(e.id).bytes(e.pub).bytes(e.priv)
            put(signed)
            o.u8(if (previousSigned != null) 1 else 0)
            previousSigned?.let { put(it) }
            o.u32(oneTime.size.toLong())
            oneTime.values.forEach { put(it) }
            return o.toByteArray()
        }

    companion object {
        private fun newEntry(): Entry = RatchetKem.generate().let { Entry(Prim.random(16), it.first, it.second) }

        /** Новое хранилище: подписанный ключ + oneTime одноразовых. */
        @JvmStatic
        @JvmOverloads
        fun create(owner: SecretKeys, oneTime: Int = 100): PrekeyStore {
            val s = PrekeyStore(owner.publicKeys.fingerprint.copyOf(), newEntry(), null, LinkedHashMap())
            if (oneTime > 0) s.addOneTime(oneTime)
            return s
        }

        @JvmStatic
        @Throws(CitadelException::class)
        fun restore(data: ByteArray): PrekeyStore {
            val r = Format.open(data, Format.PREKEY_STORE)
            val fp = r.raw(32)
            fun get() = Entry(r.raw(16), r.bytes(), r.bytes())
            val signed = get()
            val prev = if (r.u8() == 1) get() else null
            val n = r.u32()
            if (n > 100_000) throw CitadelException("Повреждённое хранилище")
            val ot = LinkedHashMap<String, Entry>()
            repeat(n.toInt()) { get().let { ot[it.id.toHex()] = it } }
            r.end()
            return PrekeyStore(fp, signed, prev, ot)
        }
    }
}
