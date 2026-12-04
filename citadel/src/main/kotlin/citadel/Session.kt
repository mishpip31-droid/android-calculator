package citadel

import org.bouncycastle.crypto.params.AsymmetricKeyParameter

/**
 * Защищённая переписка с постоянной сменой ключей («храповик», как в Signal, но с замками Цитадели).
 *
 * * Первое сообщение — полный гибрид из четырёх KEM на ключ получателя + три подписи отправителя.
 * * Каждое сообщение шифруется своим ключом, который сразу уничтожается (прямая секретность).
 * * При каждой смене направления — новый обмен ключами X25519 + ML-KEM-1024, результат
 *   подмешивается в корневой ключ: после кражи состояния защита восстанавливается сама.
 * * Корневой ключ — цепочка от начального секрета из четырёх замков: чтобы прочитать
 *   переписку, их по-прежнему нужно сломать все.
 * * Потерянные и переставленные сообщения расшифровываются; повтор отвергается;
 *   испорченное сообщение не меняет состояние.
 *
 * Состояние содержит секреты: храните [encoded] только зашифрованным (encryptWithPassword).
 */
/** Начало переписки: сессия и пакет, который нужно отправить собеседнику. */
class SessionStart(val session: Session, val packet: ByteArray)

/** Принятое первое сообщение: сессия, текст и отправитель (сверьте sender.isFrom(его ключ)). */
class SessionAccepted(val session: Session, val message: ByteArray, val sender: Signer)

class Session private constructor(
    /** Идентификатор переписки (16 байт). */
    val id: ByteArray,
    /** Отпечаток собеседника: сверьте с его ключом (Signer.isFrom / PublicKeys.fingerprint). */
    val peerFingerprint: ByteArray,
    private var root: ByteArray,
    private var sendChain: ByteArray?,
    private var sendN: Long,
    private var prevSendN: Long,
    private var sendHeader: RatchetHeader,
    private val myRatchets: MutableList<RatchetPair>,
    private var peerRatchet: ByteArray?,
    private var recvChain: ByteArray?,
    private var recvN: Long,
    private val skipped: LinkedHashMap<String, ByteArray>,
) {
    /** Наша текущая ратчет-пара и то, что передаётся в заголовке. */
    private class RatchetHeader(val pub: ByteArray, val ct: ByteArray, val target: ByteArray)

    private class RatchetPair(val pub: ByteArray, val priv: ByteArray) {
        val id: ByteArray get() = Prim.sha3(256, pub)
    }

    val peerFingerprintText: String get() = fingerprintText(peerFingerprint)

    /** Шифрует очередное сообщение. */
    @Throws(CitadelException::class)
    fun encrypt(message: ByteArray): ByteArray {
        val ck = sendChain ?: throw CitadelException("Сессия ещё не готова к отправке")
        val n = sendN
        val (mk, next) = chainStep(ck)
        val salt = Prim.random(32)
        val header = Format.header(Format.SESSION_MESSAGE).raw(id)
            .bytes(sendHeader.pub).bytes(sendHeader.ct).raw(sendHeader.target)
            .u32(prevSendN).u32(n).raw(salt)
            .toByteArray()
        val sealed = Payload.seal(mk, salt, header, message)
        mk.fill(0)
        ck.fill(0)
        sendChain = next
        sendN = n + 1
        return Out().raw(header).bytes(sealed).toByteArray()
    }

    /**
     * Расшифровывает сообщение собеседника. При любой ошибке состояние не меняется —
     * следующее правильное сообщение расшифруется как обычно.
     */
    @Throws(CitadelException::class)
    fun decrypt(packet: ByteArray): ByteArray {
        val r = Format.open(packet, Format.SESSION_MESSAGE)
        val sid = r.raw(16)
        if (!Prim.ctEquals(sid, id)) throw CitadelException("Сообщение из другой переписки")
        val ratchetPub = r.bytes()
        val ct = r.bytes()
        val target = r.raw(32)
        val pn = r.u32()
        val n = r.u32()
        val salt = r.raw(32)
        val header = packet.copyOfRange(0, r.position)
        val sealed = r.bytes()
        r.end()

        // Работаем с копией состояния: применяем изменения только после успешной расшифровки.
        val work = copy()
        val mk = work.messageKey(ratchetPub, ct, target, pn, n)
        val plain = try {
            Payload.open(mk, salt, header, sealed)
        } finally {
            mk.fill(0)
        }
        commit(work)
        return plain
    }

    /** Состояние для сохранения. Содержит секреты — храните только зашифрованным. */
    val encoded: ByteArray
        get() {
            val o = Format.header(Format.SESSION_STATE).raw(id).raw(peerFingerprint).bytes(root)
            o.bytes(sendChain ?: ByteArray(0)).u32(sendN).u32(prevSendN)
            o.bytes(sendHeader.pub).bytes(sendHeader.ct).raw(sendHeader.target)
            o.u8(myRatchets.size)
            for (p in myRatchets) o.bytes(p.pub).bytes(p.priv)
            o.bytes(peerRatchet ?: ByteArray(0)).bytes(recvChain ?: ByteArray(0)).u32(recvN)
            o.u32(skipped.size.toLong())
            for ((k, v) in skipped) o.bytes(Prim.utf8(k)).bytes(v)
            return o.toByteArray()
        }

    // ---------- Внутреннее устройство ----------

    private fun messageKey(ratchetPub: ByteArray, ct: ByteArray, target: ByteArray, pn: Long, n: Long): ByteArray {
        skipped.remove(skipKey(ratchetPub, n))?.let { return it }

        val current = peerRatchet
        if (current == null || !Prim.ctEquals(Prim.sha3(256, ratchetPub), Prim.sha3(256, current))) {
            // Новая цепочка собеседника: досохраняем ключи старой и делаем шаг храповика.
            if (ct.isEmpty()) throw CitadelException("Повреждённое сообщение: нет обмена ключами")
            if (current != null && recvChain != null) skipUntil(current, pn)
            ratchetStep(ratchetPub, ct, target)
        }
        skipUntil(ratchetPub, n)
        val ck = recvChain ?: throw CitadelException("Повреждённое сообщение")
        val (mk, next) = chainStep(ck)
        ck.fill(0)
        recvChain = next
        recvN = n + 1
        return mk
    }

    private fun skipUntil(ratchetPub: ByteArray, until: Long) {
        val ck0 = recvChain ?: return
        if (until < recvN) return
        if (until - recvN > MAX_SKIP) throw CitadelException("Пропущено слишком много сообщений")
        var ck = ck0
        while (recvN < until) {
            val (mk, next) = chainStep(ck)
            skipped[skipKey(ratchetPub, recvN)] = mk
            ck = next
            recvN++
        }
        recvChain = ck
        while (skipped.size > MAX_SKIPPED_TOTAL) skipped.remove(skipped.keys.first())
    }

    /** Полный шаг: принимаем новую ратчет-пару собеседника и сразу создаём свою. */
    private fun ratchetStep(peerPub: ByteArray, ct: ByteArray, target: ByteArray) {
        // Половина «приём»: декапсуляция нашим ключом, на который зашифровал собеседник.
        val mine = myRatchets.firstOrNull { Prim.ctEquals(it.id, target) }
            ?: throw CitadelException("Повреждённое сообщение: неизвестный ключ получателя")
        val ss = decapsulate(mine.priv, ct)
        val (r1, recv) = rootStep(root, ss, Prim.lp(ct, peerPub))
        ss.fill(0)
        root.fill(0)
        root = r1
        recvChain = recv
        recvN = 0
        peerRatchet = peerPub

        // Половина «отправка»: новая своя пара и обмен ключами на ключ собеседника.
        newSendChain(peerPub)
    }

    private fun newSendChain(peerPub: ByteArray) {
        val pair = generatePair()
        val (ct2, ss2) = encapsulate(peerPub)
        val (r2, send) = rootStep(root, ss2, Prim.lp(ct2, pair.pub))
        ss2.fill(0)
        root.fill(0)
        root = r2
        sendChain?.fill(0)
        sendChain = send
        prevSendN = sendN
        sendN = 0
        sendHeader = RatchetHeader(pair.pub, ct2, Prim.sha3(256, peerPub))
        myRatchets.add(0, pair)
        while (myRatchets.size > KEEP_RATCHETS) myRatchets.removeAt(myRatchets.size - 1).priv.fill(0)
    }

    private fun copy() = Session(
        id, peerFingerprint, root.copyOf(), sendChain?.copyOf(), sendN, prevSendN, sendHeader,
        myRatchets.map { RatchetPair(it.pub, it.priv.copyOf()) }.toMutableList(),
        peerRatchet, recvChain?.copyOf(), recvN, LinkedHashMap(skipped.mapValues { it.value.copyOf() }),
    )

    private fun commit(w: Session) {
        root = w.root
        sendChain = w.sendChain
        sendN = w.sendN
        prevSendN = w.prevSendN
        sendHeader = w.sendHeader
        myRatchets.clear()
        myRatchets.addAll(w.myRatchets)
        peerRatchet = w.peerRatchet
        recvChain = w.recvChain
        recvN = w.recvN
        skipped.clear()
        skipped.putAll(w.skipped)
    }

    companion object {
        private const val MAX_SKIP = 1000L
        private const val MAX_SKIPPED_TOTAL = 2000
        private const val KEEP_RATCHETS = 3

        /**
         * Начать переписку: первое сообщение защищено четырьмя замками на ключ получателя
         * и подписано тремя подписями отправителя. Возвращает сессию и пакет для отправки.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CitadelException::class)
        fun start(
            me: SecretKeys,
            peer: PublicKeys,
            firstMessage: ByteArray,
            prekeys: PrekeyBundle? = null,
        ): SessionStart {
            val sid = Prim.random(16)
            val secrets = ArrayList<ByteArray>()
            val cts = ArrayList<ByteArray>()
            for (k in HybridKem.ALL) {
                val (ct, ss) = k.encapsulate(peer.kem.getValue(k))
                cts += ct
                secrets += ss
            }
            val identityCts = cts.toList()

            // Предварительные ключи: подписанный + один одноразовый (прямая секретность первого сообщения).
            val pre = Out()
            if (prekeys == null) {
                pre.u8(0)
            } else {
                if (!prekeys.isSignedBy(peer)) throw CitadelException("Набор предварительных ключей не подписан получателем")
                val (cs, ss) = RatchetKem.encapsulate(prekeys.signedPub)
                cts += cs
                secrets += ss
                val ot = if (prekeys.oneTime.isEmpty()) null else prekeys.oneTime[Prim.rng.nextInt(prekeys.oneTime.size)]
                pre.u8(if (ot == null) 1 else 2).raw(prekeys.signedId).bytes(cs)
                if (ot != null) {
                    val (co, so) = RatchetKem.encapsulate(ot.second)
                    cts += co
                    secrets += so
                    pre.raw(ot.first).bytes(co)
                }
            }
            val k0 = HybridKem.combine(secrets, cts, peer.fingerprint)
            secrets.forEach { it.fill(0) }

            val pair = generatePair()
            val salt = Prim.random(32)
            val h = Format.header(Format.SESSION_INIT).raw(sid).raw(peer.fingerprint).u8(identityCts.size)
            HybridKem.ALL.forEachIndexed { i, k -> h.u8(k.id).bytes(identityCts[i]) }
            h.raw(pre.toByteArray())
            h.bytes(pair.pub).raw(salt)
            val header = h.toByteArray()

            val (root, chain) = initialKeys(k0, sid, header)
            k0.fill(0)
            val (mk, next) = chainStep(chain)
            chain.fill(0)

            val digest = initDigest(header)
            val inner = Out().raw(Prim.sha3(256, me.publicKeys.kemPart)).bytes(me.publicKeys.sigPart)
            inner.u8(HybridSig.ALL.size)
            for (s in HybridSig.ALL) inner.u8(s.id).bytes(s.sign(me.sig.getValue(s), digest))
            inner.bytes(firstMessage)
            val sealed = Payload.seal(mk, salt, header, inner.toByteArray())
            mk.fill(0)

            val session = Session(
                id = sid,
                peerFingerprint = peer.fingerprint,
                root = root,
                sendChain = next,
                sendN = 1,
                prevSendN = 0,
                sendHeader = RatchetHeader(pair.pub, ByteArray(0), ByteArray(32)),
                myRatchets = mutableListOf(pair),
                peerRatchet = null,
                recvChain = null,
                recvN = 0,
                skipped = LinkedHashMap(),
            )
            return SessionStart(session, Out().raw(header).bytes(sealed).toByteArray())
        }

        /**
         * Принять первое сообщение: проверяются все три подписи отправителя.
         * Сверьте accepted.sender с известным ключом собеседника (isFrom).
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CitadelException::class)
        fun accept(me: SecretKeys, packet: ByteArray, prekeys: PrekeyStore? = null): SessionAccepted {
            val r = Format.open(packet, Format.SESSION_INIT)
            val sid = r.raw(16)
            val fp = r.raw(32)
            if (!Prim.ctEquals(fp, me.publicKeys.fingerprint)) throw CitadelException("Сообщение для другого ключа")
            val cts = LinkedHashMap<Kem, ByteArray>()
            repeat(r.u8()) {
                val k = Kem.byId(r.u8())
                cts[k] = r.bytes()
            }
            if (cts.keys.toList() != HybridKem.ALL) throw CitadelException("Повреждённые данные")
            val preMode = r.u8()
            if (preMode !in 0..2) throw CitadelException("Повреждённые данные")
            val spkId = if (preMode >= 1) r.raw(16) else null
            val spkCt = if (preMode >= 1) r.bytes() else null
            val opkId = if (preMode == 2) r.raw(16) else null
            val opkCt = if (preMode == 2) r.bytes() else null
            val peerPub = r.bytes()
            val salt = r.raw(32)
            val header = packet.copyOfRange(0, r.position)
            val sealed = r.bytes()
            r.end()
            decodePeerPub(peerPub) // проверка формата

            val secrets = HybridKem.ALL.map { k -> k.decapsulate(me.kem.getValue(k), cts.getValue(k)) }.toMutableList()
            val allCts = HybridKem.ALL.map { cts.getValue(it) }.toMutableList()
            if (preMode >= 1) {
                val store = prekeys ?: throw CitadelException("Сообщение использует предварительные ключи: нужно хранилище PrekeyStore")
                if (!Prim.ctEquals(store.ownerFingerprint, fp)) throw CitadelException("Чужое хранилище ключей")
                val sk = store.signedSecret(spkId!!) ?: throw CitadelException("Подписанный предварительный ключ устарел")
                secrets += RatchetKem.decapsulate(sk, spkCt!!)
                allCts += spkCt
                if (preMode == 2) {
                    val ok = store.oneTimeSecret(opkId!!)
                        ?: throw CitadelException("Одноразовый ключ уже использован или неизвестен")
                    secrets += RatchetKem.decapsulate(ok, opkCt!!)
                    allCts += opkCt
                }
            }
            val k0 = HybridKem.combine(secrets, allCts, fp)
            secrets.forEach { it.fill(0) }
            val (root, chain) = initialKeys(k0, sid, header)
            k0.fill(0)
            val (mk, next) = chainStep(chain)
            val plain = try {
                Payload.open(mk, salt, header, sealed)
            } finally {
                mk.fill(0)
            }

            val ir = In(plain)
            val kemHash = ir.raw(32)
            val sigPart = ir.bytes()
            val sigKeys = In(sigPart).let { sr -> readSigPart(sr).also { sr.end() } }
            val sigs = LinkedHashMap<Sig, ByteArray>()
            repeat(ir.u8()) {
                val s = Sig.byId(ir.u8())
                sigs[s] = ir.bytes()
            }
            val message = ir.bytes()
            ir.end()
            val digest = initDigest(header)
            val ok = sigs.keys == HybridSig.ALL.toSet() &&
                HybridSig.ALL.all { s -> s.verify(sigKeys.getValue(s), digest, sigs.getValue(s)) }
            if (!ok) throw CitadelException("Подпись отправителя неверна")
            val sender = Signer(fingerprintOf(kemHash, sigPart), sigKeys)
            // Всё проверено — одноразовый ключ уничтожается (сохраните хранилище!).
            if (opkId != null) prekeys!!.consume(opkId)

            val session = Session(
                id = sid,
                peerFingerprint = sender.fingerprint,
                root = root,
                sendChain = null,
                sendN = 0,
                prevSendN = 0,
                sendHeader = RatchetHeader(ByteArray(0), ByteArray(0), ByteArray(32)),
                myRatchets = mutableListOf(),
                peerRatchet = peerPub,
                recvChain = next,
                recvN = 1,
                skipped = LinkedHashMap(),
            )
            // Сразу готовим свою цепочку отправки: новая пара + обмен ключами на ключ инициатора.
            session.newSendChain(peerPub)
            return SessionAccepted(session, message, sender)
        }

        /** Восстановить сохранённое состояние. */
        @JvmStatic
        @Throws(CitadelException::class)
        fun restore(data: ByteArray): Session {
            val r = Format.open(data, Format.SESSION_STATE)
            val sid = r.raw(16)
            val fp = r.raw(32)
            val root = r.bytes()
            val send = r.bytes().takeIf { it.isNotEmpty() }
            val sendN = r.u32()
            val prevN = r.u32()
            val hdr = RatchetHeader(r.bytes(), r.bytes(), r.raw(32))
            val mine = MutableList(r.u8()) { RatchetPair(r.bytes(), r.bytes()) }
            val peer = r.bytes().takeIf { it.isNotEmpty() }
            val recv = r.bytes().takeIf { it.isNotEmpty() }
            val recvN = r.u32()
            val skipped = LinkedHashMap<String, ByteArray>()
            repeat(r.u32().toInt().coerceAtMost(MAX_SKIPPED_TOTAL + 1)) {
                skipped[String(r.bytes(), Charsets.UTF_8)] = r.bytes()
            }
            r.end()
            if (root.size != 64) throw CitadelException("Повреждённое состояние")
            return Session(sid, fp, root, send, sendN, prevN, hdr, mine, peer, recv, recvN, skipped)
        }

        // ---------- Ключевые функции ----------

        private fun initialKeys(k0: ByteArray, sid: ByteArray, header: ByteArray): Pair<ByteArray, ByteArray> {
            val m = Prim.dualKdf(k0, Prim.sha3(512, Prim.lp(sid, header)), "session-init", 96)
            return m.copyOfRange(0, 64) to m.copyOfRange(64, 96)
        }

        /** Корневой шаг: (новый корень 64, новая цепочка 32) из старого корня и свежего секрета. */
        private fun rootStep(root: ByteArray, ss: ByteArray, transcript: ByteArray): Pair<ByteArray, ByteArray> {
            val m = Prim.dualKdf(Prim.lp(root, ss), Prim.sha3(512, transcript), "session-ratchet", 96)
            return m.copyOfRange(0, 64) to m.copyOfRange(64, 96)
        }

        /** Шаг цепочки: (ключ сообщения 64, следующий ключ цепочки 32). Старый ключ не восстановить. */
        private fun chainStep(ck: ByteArray): Pair<ByteArray, ByteArray> =
            Prim.kmac256(ck, "Citadel-v1/session-message-key", ByteArray(0), 64) to
                Prim.kmac256(ck, "Citadel-v1/session-chain", ByteArray(0), 32)

        private fun initDigest(header: ByteArray) =
            Prim.sha3(512, Prim.lp(Prim.utf8("Citadel-v1/session-init"), header))

        private fun skipKey(pub: ByteArray, n: Long) = Prim.sha3(256, pub).toHex() + ":" + n

        private fun generatePair(): RatchetPair = RatchetKem.generate().let { RatchetPair(it.first, it.second) }

        private fun decodePeerPub(pub: ByteArray) = RatchetKem.decodePublic(pub)

        private fun encapsulate(peerPub: ByteArray) = RatchetKem.encapsulate(peerPub)

        private fun decapsulate(priv: ByteArray, ct: ByteArray) = RatchetKem.decapsulate(priv, ct)
    }
}
