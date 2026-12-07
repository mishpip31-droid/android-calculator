package citadel

/** Начало переписки: сессия и пакет, который нужно отправить собеседнику. */
class SessionStart(val session: Session, val packet: ByteArray)

/** Принятое первое сообщение: сессия, текст и отправитель (сверьте sender.isFrom(его ключ)). */
class SessionAccepted(val session: Session, val message: ByteArray, val sender: Signer)

/**
 * Защищённая переписка с постоянной сменой ключей («храповик», как в Signal, но с замками Цитадели).
 *
 * * Первое сообщение — полный гибрид из четырёх KEM на ключ получателя (+ предварительные ключи)
 *   и три подписи отправителя.
 * * Каждое сообщение шифруется своим ключом, который сразу уничтожается (прямая секретность).
 * * При каждой смене направления — новый обмен X25519 + ML-KEM-1024, результат подмешивается
 *   в корневой ключ: после кражи состояния защита восстанавливается сама.
 * * Заголовки зашифрованы ключами, которые тоже меняются; все заголовки одного размера,
 *   текст выравнивается блоками по 256 байт; в открытом виде нет ни номера переписки,
 *   ни отпечатков — посторонний видит только «какой-то шифротекст».
 * * Потерянные и переставленные сообщения расшифровываются; повтор отвергается;
 *   испорченное сообщение не меняет состояние.
 *
 * Состояние содержит секреты: храните [encoded] только зашифрованным (encryptWithPassword).
 */
class Session private constructor(private var st: State) {
    /** Идентификатор переписки (16 байт, для приложения; в сообщениях не передаётся). */
    val id: ByteArray get() = st.id

    /** Отпечаток собеседника: сверьте с его ключом. */
    val peerFingerprint: ByteArray get() = st.peerFp

    val peerFingerprintText: String get() = fingerprintText(st.peerFp)

    private class Pair2(val pub: ByteArray, val priv: ByteArray) {
        val id: ByteArray get() = Prim.sha3(256, pub)
    }

    private class Outgoing(val pub: ByteArray, val ct: ByteArray, val target: ByteArray)

    /** Всё состояние — одним объектом, чтобы расшифровка была транзакционной (копия → проверка → замена). */
    private class State(
        val id: ByteArray,
        val peerFp: ByteArray,
        var root: ByteArray,
        var sendChain: ByteArray?,
        var sendN: Long,
        var prevSendN: Long,
        var outgoing: Outgoing,
        var sendHK: ByteArray?,
        var nextSendHK: ByteArray,
        val mine: MutableList<Pair2>,
        var peerRatchet: ByteArray?,
        var recvChain: ByteArray?,
        var recvN: Long,
        var recvHK: ByteArray?,
        var nextRecvHK: ByteArray,
        /** Пропущенные ключи сообщений: "hex(ключ заголовка):номер" → ключ сообщения. */
        val skipped: LinkedHashMap<String, ByteArray>,
    ) {
        fun copy() = State(
            id, peerFp, root.copyOf(), sendChain?.copyOf(), sendN, prevSendN, outgoing,
            sendHK?.copyOf(), nextSendHK.copyOf(),
            mine.map { Pair2(it.pub, it.priv.copyOf()) }.toMutableList(),
            peerRatchet, recvChain?.copyOf(), recvN, recvHK?.copyOf(), nextRecvHK.copyOf(),
            LinkedHashMap(skipped.mapValues { it.value.copyOf() }),
        )
    }

    /** Шифрует очередное сообщение. */
    @Throws(CitadelException::class)
    fun encrypt(message: ByteArray): ByteArray = encryptPaddedBody(blockPad(message, BLOCK))

    /**
     * Шифрует сообщение с фиксированной длиной тела. Выбирайте одинаковый размер для всех
     * сообщений, длину которых нужно скрыть. Размер кратен 256 и включает 4 байта длины.
     * Получатель открывает пакет обычным [decrypt].
     */
    @Throws(CitadelException::class)
    fun encryptPadded(message: ByteArray, paddedBodySize: Int): ByteArray {
        if (paddedBodySize < BLOCK || paddedBodySize % BLOCK != 0) {
            throw CitadelException("Размер тела должен быть положительным и кратным $BLOCK")
        }
        if (message.size > paddedBodySize - 4) {
            throw CitadelException("Сообщение не помещается в тело выбранного размера")
        }
        return encryptPaddedBody(blockPad(message, paddedBodySize, fixed = true))
    }

    private fun encryptPaddedBody(body: ByteArray): ByteArray {
        val s = st
        val ck = s.sendChain ?: throw CitadelException("Сессия ещё не готова к отправке")
        val hk = s.sendHK ?: throw CitadelException("Сессия ещё не готова к отправке")
        val n = s.sendN
        val (mk, next) = chainStep(ck)
        val payloadSalt = Prim.random(32)
        val headerPlain = Out().bytes(s.outgoing.pub).bytes(s.outgoing.ct).raw(s.outgoing.target)
            .u32(s.prevSendN).u32(n).raw(payloadSalt).toByteArray()
        val encHeader = sealHeader(hk, headerPlain)
        val aad = Prim.lp(PREFIX, encHeader)
        val sealed = Payload.seal(mk, payloadSalt, aad, body)
        mk.fill(0)
        ck.fill(0)
        s.sendChain = next
        s.sendN = n + 1
        return Out().raw(PREFIX).bytes(encHeader).bytes(sealed).toByteArray()
    }

    /**
     * Расшифровывает сообщение собеседника. При любой ошибке состояние не меняется —
     * следующее правильное сообщение расшифруется как обычно.
     */
    @Throws(CitadelException::class)
    fun decrypt(packet: ByteArray): ByteArray {
        val r = Format.open(packet, Format.SESSION_MESSAGE)
        val encHeader = r.bytes()
        val sealed = r.bytes()
        r.end()

        val w = st.copy()
        val mk = messageKey(w, encHeader)
        val aad = Prim.lp(PREFIX, encHeader)
        val plain = try {
            blockUnpad(Payload.open(mk.first, mk.second, aad, sealed))
        } finally {
            mk.first.fill(0)
        }
        st = w
        return plain
    }

    /** Состояние для сохранения. Содержит секреты — храните только зашифрованным. */
    val encoded: ByteArray
        get() {
            val s = st
            val o = Format.header(Format.SESSION_STATE).raw(s.id).raw(s.peerFp).bytes(s.root)
            o.bytes(s.sendChain ?: ByteArray(0)).u32(s.sendN).u32(s.prevSendN)
            o.bytes(s.outgoing.pub).bytes(s.outgoing.ct).raw(s.outgoing.target)
            o.bytes(s.sendHK ?: ByteArray(0)).bytes(s.nextSendHK)
            o.u8(s.mine.size)
            for (p in s.mine) o.bytes(p.pub).bytes(p.priv)
            o.bytes(s.peerRatchet ?: ByteArray(0)).bytes(s.recvChain ?: ByteArray(0)).u32(s.recvN)
            o.bytes(s.recvHK ?: ByteArray(0)).bytes(s.nextRecvHK)
            o.u32(s.skipped.size.toLong())
            for ((k, v) in s.skipped) o.bytes(Prim.utf8(k)).bytes(v)
            return o.toByteArray()
        }

    companion object {
        private const val MAX_SKIP = 1000L
        private const val MAX_SKIPPED_TOTAL = 2000
        private const val KEEP_RATCHETS = 3
        private const val BLOCK = 256
        private const val HEADER_SIZE = 4096
        private val PREFIX = Format.header(Format.SESSION_MESSAGE).toByteArray()

        // ---------- Начало переписки ----------

        /**
         * Начать переписку: первое сообщение защищено четырьмя замками на ключ получателя
         * (и предварительными ключами, если дан набор) и подписано тремя подписями отправителя.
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

            val pair = newPair()
            val salt = Prim.random(32)
            // В открытом виде нет отпечатка получателя: по сообщению не видно, кому оно.
            val h = Format.header(Format.SESSION_INIT).raw(sid).u8(identityCts.size)
            HybridKem.ALL.forEachIndexed { i, k -> h.u8(k.id).bytes(identityCts[i]) }
            h.raw(pre.toByteArray())
            h.bytes(pair.pub).raw(salt)
            val header = h.toByteArray()

            val init = initialKeys(k0, sid, header)
            k0.fill(0)
            val (mk, next) = chainStep(init.chain)
            init.chain.fill(0)

            val senderKem = Prim.sha3(256, me.publicKeys.kemPart)
            // Подпись закрывает заголовок, личность отправителя и сам текст первого сообщения.
            val digest = initDigest(header, senderKem, firstMessage)
            val inner = Out().raw(senderKem).bytes(me.publicKeys.sigPart)
            inner.u8(HybridSig.ALL.size)
            for (s in HybridSig.ALL) inner.u8(s.id).bytes(s.sign(me.sig.getValue(s), digest))
            inner.bytes(blockPad(firstMessage, BLOCK))
            val sealed = Payload.seal(mk, salt, header, inner.toByteArray())
            mk.fill(0)

            val state = State(
                id = sid,
                peerFp = peer.fingerprint,
                root = init.root,
                sendChain = next,
                sendN = 1,
                prevSendN = 0,
                outgoing = Outgoing(pair.pub, ByteArray(0), ByteArray(32)),
                sendHK = init.hkA,
                nextSendHK = init.nhkA,
                mine = mutableListOf(pair),
                peerRatchet = null,
                recvChain = null,
                recvN = 0,
                recvHK = null,
                nextRecvHK = init.nhkB,
                skipped = LinkedHashMap(),
            )
            return SessionStart(Session(state), Out().raw(header).bytes(sealed).toByteArray())
        }

        /**
         * Принять первое сообщение: проверяются все три подписи отправителя.
         * Сверьте accepted.sender с известным ключом собеседника (isFrom).
         * Если использованы предварительные ключи — сохраните prekeys после вызова.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CitadelException::class)
        fun accept(me: SecretKeys, packet: ByteArray, prekeys: PrekeyStore? = null): SessionAccepted {
            val fp = me.publicKeys.fingerprint
            val r = Format.open(packet, Format.SESSION_INIT)
            val sid = r.raw(16)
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
            RatchetKem.decodePublic(peerPub) // проверка формата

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
            val init = initialKeys(k0, sid, header)
            k0.fill(0)
            val (mk, next) = chainStep(init.chain)
            val plain = try {
                Payload.open(mk, salt, header, sealed)
            } catch (e: CitadelException) {
                throw CitadelException("Не удалось открыть: сообщение не для этого ключа или изменено", e)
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
            val message = blockUnpad(ir.bytes())
            ir.end()
            val digest = initDigest(header, kemHash, message)
            val ok = sigs.keys == HybridSig.ALL.toSet() &&
                HybridSig.ALL.all { s -> s.verify(sigKeys.getValue(s), digest, sigs.getValue(s)) }
            if (!ok) throw CitadelException("Подпись отправителя неверна")
            val sender = Signer(fingerprintOf(kemHash, sigPart), sigKeys)
            // Всё проверено — одноразовый ключ уничтожается (сохраните хранилище!).
            if (opkId != null) prekeys!!.consume(opkId)

            val state = State(
                id = sid,
                peerFp = sender.fingerprint,
                root = init.root,
                sendChain = null,
                sendN = 0,
                prevSendN = 0,
                outgoing = Outgoing(ByteArray(0), ByteArray(0), ByteArray(32)),
                sendHK = null,
                nextSendHK = init.nhkB,
                mine = mutableListOf(),
                peerRatchet = peerPub,
                recvChain = next,
                recvN = 1,
                recvHK = init.hkA,
                nextRecvHK = init.nhkA,
                skipped = LinkedHashMap(),
            )
            // Сразу готовим свою цепочку отправки: новая пара + обмен ключами на ключ инициатора.
            newSendChain(state, peerPub)
            return SessionAccepted(Session(state), message, sender)
        }

        /** Восстановить сохранённое состояние. */
        @JvmStatic
        @Throws(CitadelException::class)
        fun restore(data: ByteArray): Session {
            val r = Format.open(data, Format.SESSION_STATE)
            fun opt() = r.bytes().takeIf { it.isNotEmpty() }
            val sid = r.raw(16)
            val fp = r.raw(32)
            val root = r.bytes()
            val send = opt()
            val sendN = r.u32()
            val prevN = r.u32()
            val out = Outgoing(r.bytes(), r.bytes(), r.raw(32))
            val shk = opt()
            val nshk = r.bytes()
            val mine = MutableList(r.u8()) { Pair2(r.bytes(), r.bytes()) }
            val peer = opt()
            val recv = opt()
            val recvN = r.u32()
            val rhk = opt()
            val nrhk = r.bytes()
            val skipped = LinkedHashMap<String, ByteArray>()
            val count = r.u32()
            if (count > MAX_SKIPPED_TOTAL) throw CitadelException("Повреждённое состояние")
            repeat(count.toInt()) { skipped[String(r.bytes(), Charsets.UTF_8)] = r.bytes() }
            r.end()
            if (root.size != 64 || nshk.size != 32 || nrhk.size != 32) throw CitadelException("Повреждённое состояние")
            return Session(State(sid, fp, root, send, sendN, prevN, out, shk, nshk, mine, peer, recv, recvN, rhk, nrhk, skipped))
        }

        // ---------- Приём: какой ключ подходит к заголовку ----------

        /** Возвращает (ключ сообщения, соль данных); меняет только рабочую копию состояния. */
        private fun messageKey(s: State, encHeader: ByteArray): Pair<ByteArray, ByteArray> {
            // 1. Пропущенные ранее сообщения (по их ключам заголовков).
            for (hkHex in s.skipped.keys.map { it.substringBefore(':') }.distinct()) {
                val h = openHeader(hkHex.hexToBytes(), encHeader) ?: continue
                // Нет в пропущенных — это может быть следующее сообщение той же (текущей) цепочки.
                s.skipped.remove("$hkHex:${h.n}")?.let { return it to h.salt }
                break
            }
            // 2. Текущая цепочка собеседника.
            s.recvHK?.let { hk ->
                val h = openHeader(hk, encHeader) ?: return@let
                if (h.n < s.recvN) throw CitadelException("Повтор сообщения")
                return chainKey(s, h)
            }
            // 3. Новая цепочка собеседника: шаг храповика.
            val h = openHeader(s.nextRecvHK, encHeader)
                ?: throw CitadelException("Не удалось расшифровать: сообщение не из этой переписки или изменено")
            if (h.ct.isEmpty()) throw CitadelException("Повреждённое сообщение: нет обмена ключами")
            if (s.recvChain != null && s.recvHK != null) skipUntil(s, s.recvHK!!, h.pn)
            ratchetStep(s, h)
            return chainKey(s, h)
        }

        private class Header(val pub: ByteArray, val ct: ByteArray, val target: ByteArray, val pn: Long, val n: Long, val salt: ByteArray)

        private fun openHeader(hk: ByteArray, encHeader: ByteArray): Header? {
            if (encHeader.size < 32) return null
            val plain = try {
                Payload.open(hk, encHeader.copyOf(32), PREFIX, encHeader.copyOfRange(32, encHeader.size))
            } catch (e: CitadelException) {
                return null
            }
            val r = In(blockUnpad(plain))
            val h = Header(r.bytes(), r.bytes(), r.raw(32), r.u32(), r.u32(), r.raw(32))
            r.end()
            return h
        }

        private fun sealHeader(hk: ByteArray, plain: ByteArray): ByteArray {
            val salt = Prim.random(32)
            return salt + Payload.seal(hk, salt, PREFIX, blockPad(plain, HEADER_SIZE, fixed = true))
        }

        private fun chainKey(s: State, h: Header): Pair<ByteArray, ByteArray> {
            skipUntil(s, s.recvHK!!, h.n)
            val ck = s.recvChain ?: throw CitadelException("Повреждённое сообщение")
            val (mk, next) = chainStep(ck)
            ck.fill(0)
            s.recvChain = next
            s.recvN = h.n + 1
            return mk to h.salt
        }

        private fun skipUntil(s: State, hk: ByteArray, until: Long) {
            var ck = s.recvChain ?: return
            if (until < s.recvN) return
            if (until - s.recvN > MAX_SKIP) throw CitadelException("Пропущено слишком много сообщений")
            val hkHex = hk.toHex()
            while (s.recvN < until) {
                val (mk, next) = chainStep(ck)
                s.skipped["$hkHex:${s.recvN}"] = mk
                ck = next
                s.recvN++
            }
            s.recvChain = ck
            while (s.skipped.size > MAX_SKIPPED_TOTAL) s.skipped.remove(s.skipped.keys.first())
        }

        /** Полный шаг: принимаем новую пару собеседника и сразу создаём свою. */
        private fun ratchetStep(s: State, h: Header) {
            val mine = s.mine.firstOrNull { Prim.ctEquals(it.id, h.target) }
                ?: throw CitadelException("Повреждённое сообщение: неизвестный ключ получателя")
            val ss = RatchetKem.decapsulate(mine.priv, h.ct)
            val step = rootStep(s.root, ss, Prim.lp(h.ct, h.pub))
            ss.fill(0)
            s.root.fill(0)
            s.root = step.root
            s.recvHK = s.nextRecvHK
            s.nextRecvHK = step.nextHK
            s.recvChain = step.chain
            s.recvN = 0
            s.peerRatchet = h.pub
            newSendChain(s, h.pub)
        }

        private fun newSendChain(s: State, peerPub: ByteArray) {
            val pair = newPair()
            val (ct, ss) = RatchetKem.encapsulate(peerPub)
            val step = rootStep(s.root, ss, Prim.lp(ct, pair.pub))
            ss.fill(0)
            s.root.fill(0)
            s.root = step.root
            s.sendHK = s.nextSendHK
            s.nextSendHK = step.nextHK
            s.sendChain?.fill(0)
            s.sendChain = step.chain
            s.prevSendN = s.sendN
            s.sendN = 0
            s.outgoing = Outgoing(pair.pub, ct, Prim.sha3(256, peerPub))
            s.mine.add(0, pair)
            while (s.mine.size > KEEP_RATCHETS) s.mine.removeAt(s.mine.size - 1).priv.fill(0)
        }

        // ---------- Ключевые функции ----------

        private class Init(val root: ByteArray, val chain: ByteArray, val hkA: ByteArray, val nhkA: ByteArray, val nhkB: ByteArray)

        /** Начальные ключи: корень, первая цепочка и три ключа заголовков (как в Double Ratchet с шифрованием заголовков). */
        private fun initialKeys(k0: ByteArray, sid: ByteArray, header: ByteArray): Init {
            val m = Prim.dualKdf(k0, Prim.sha3(512, Prim.lp(sid, header)), "session-init-he", 192)
            return Init(m.copyOfRange(0, 64), m.copyOfRange(64, 96), m.copyOfRange(96, 128), m.copyOfRange(128, 160), m.copyOfRange(160, 192))
        }

        private class Step(val root: ByteArray, val chain: ByteArray, val nextHK: ByteArray)

        /** Корневой шаг: новый корень, новая цепочка и следующий ключ заголовков. */
        private fun rootStep(root: ByteArray, ss: ByteArray, transcript: ByteArray): Step {
            val m = Prim.dualKdf(Prim.lp(root, ss), Prim.sha3(512, transcript), "session-ratchet-he", 128)
            return Step(m.copyOfRange(0, 64), m.copyOfRange(64, 96), m.copyOfRange(96, 128))
        }

        /** Шаг цепочки: (ключ сообщения 64, следующий ключ цепочки 32). Старый ключ не восстановить. */
        private fun chainStep(ck: ByteArray): Pair<ByteArray, ByteArray> =
            Prim.kmac256(ck, "Citadel-v1/session-message-key", ByteArray(0), 64) to
                Prim.kmac256(ck, "Citadel-v1/session-chain", ByteArray(0), 32)

        private fun initDigest(header: ByteArray, senderKem: ByteArray, message: ByteArray) =
            Prim.sha3(512, Prim.lp(Prim.utf8("Citadel-v1/session-init-msg"), header, senderKem, message))

        private fun newPair(): Pair2 = RatchetKem.generate().let { Pair2(it.first, it.second) }

        /** [u32 длина][данные][нули] — до кратного block (или ровно block при fixed). */
        internal fun blockPad(data: ByteArray, block: Int, fixed: Boolean = false): ByteArray {
            val need = 4 + data.size
            val size = if (fixed) {
                if (need > block) throw CitadelException("Слишком большой заголовок")
                block
            } else {
                ((need + block - 1) / block) * block
            }
            val out = ByteArray(size)
            val n = data.size
            out[0] = (n ushr 24).toByte()
            out[1] = (n ushr 16).toByte()
            out[2] = (n ushr 8).toByte()
            out[3] = n.toByte()
            System.arraycopy(data, 0, out, 4, n)
            return out
        }

        internal fun blockUnpad(data: ByteArray): ByteArray {
            if (data.size < 4) throw CitadelException("Повреждённые данные")
            val n = ((data[0].toInt() and 0xFF) shl 24) or ((data[1].toInt() and 0xFF) shl 16) or
                ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
            if (n < 0 || n > data.size - 4) throw CitadelException("Повреждённые данные")
            return data.copyOfRange(4, 4 + n)
        }

        private fun String.hexToBytes() = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
