package citadel

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.params.AsymmetricKeyParameter
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.ParametersWithRandom
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.pqc.crypto.cmce.CMCEKEMExtractor
import org.bouncycastle.pqc.crypto.cmce.CMCEKEMGenerator
import org.bouncycastle.pqc.crypto.cmce.CMCEKeyGenerationParameters
import org.bouncycastle.pqc.crypto.cmce.CMCEKeyPairGenerator
import org.bouncycastle.pqc.crypto.cmce.CMCEParameters
import org.bouncycastle.pqc.crypto.cmce.CMCEPrivateKeyParameters
import org.bouncycastle.pqc.crypto.cmce.CMCEPublicKeyParameters
import org.bouncycastle.pqc.crypto.frodo.FrodoKEMExtractor
import org.bouncycastle.pqc.crypto.frodo.FrodoKEMGenerator
import org.bouncycastle.pqc.crypto.frodo.FrodoKeyGenerationParameters
import org.bouncycastle.pqc.crypto.frodo.FrodoKeyPairGenerator
import org.bouncycastle.pqc.crypto.frodo.FrodoParameters
import org.bouncycastle.pqc.crypto.frodo.FrodoPrivateKeyParameters
import org.bouncycastle.pqc.crypto.frodo.FrodoPublicKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAKeyPairGenerator
import org.bouncycastle.pqc.crypto.mldsa.MLDSAParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAPublicKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSASigner
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import org.bouncycastle.pqc.crypto.slhdsa.SLHDSAKeyGenerationParameters
import org.bouncycastle.pqc.crypto.slhdsa.SLHDSAKeyPairGenerator
import org.bouncycastle.pqc.crypto.slhdsa.SLHDSAParameters
import org.bouncycastle.pqc.crypto.slhdsa.SLHDSAPrivateKeyParameters
import org.bouncycastle.pqc.crypto.slhdsa.SLHDSAPublicKeyParameters
import org.bouncycastle.pqc.crypto.slhdsa.SLHDSASigner

/** Механизм инкапсуляции ключа (KEM): «замок», из которого получается общий секрет. */
internal enum class Kem(val id: Int, val title: String) {
    X25519(1, "X25519 (эллиптические кривые)"),
    ML_KEM_1024(2, "ML-KEM-1024 (решётки, FIPS 203)"),
    FRODO_1344(3, "FrodoKEM-1344 (решётки без структуры)"),
    MCELIECE_6688128(4, "Classic McEliece 6688128 (коды Гоппы)"),
    ;

    fun generate(rnd: java.security.SecureRandom = Prim.rng): AsymmetricCipherKeyPair = when (this) {
        X25519 -> X25519KeyPairGenerator().apply { init(X25519KeyGenerationParameters(rnd)) }.generateKeyPair()
        ML_KEM_1024 -> MLKEMKeyPairGenerator().apply {
            init(MLKEMKeyGenerationParameters(rnd, MLKEMParameters.ml_kem_1024))
        }.generateKeyPair()
        FRODO_1344 -> FrodoKeyPairGenerator().apply {
            init(FrodoKeyGenerationParameters(rnd, FrodoParameters.frodokem1344shake))
        }.generateKeyPair()
        MCELIECE_6688128 -> CMCEKeyPairGenerator().apply {
            init(CMCEKeyGenerationParameters(rnd, CMCEParameters.mceliece6688128r3))
        }.generateKeyPair()
    }

    fun encodePublic(k: AsymmetricKeyParameter): ByteArray = when (this) {
        X25519 -> (k as X25519PublicKeyParameters).encoded
        ML_KEM_1024 -> (k as MLKEMPublicKeyParameters).encoded
        FRODO_1344 -> (k as FrodoPublicKeyParameters).encoded
        MCELIECE_6688128 -> (k as CMCEPublicKeyParameters).encoded
    }

    fun encodePrivate(k: AsymmetricKeyParameter): ByteArray = when (this) {
        X25519 -> (k as X25519PrivateKeyParameters).encoded
        ML_KEM_1024 -> (k as MLKEMPrivateKeyParameters).encoded
        FRODO_1344 -> (k as FrodoPrivateKeyParameters).encoded
        MCELIECE_6688128 -> (k as CMCEPrivateKeyParameters).encoded
    }

    fun decodePublic(b: ByteArray): AsymmetricKeyParameter = guard {
        when (this) {
            X25519 -> X25519PublicKeyParameters(b, 0)
            ML_KEM_1024 -> MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_1024, b)
            FRODO_1344 -> FrodoPublicKeyParameters(FrodoParameters.frodokem1344shake, b)
            MCELIECE_6688128 -> CMCEPublicKeyParameters(CMCEParameters.mceliece6688128r3, b)
        }
    }

    fun decodePrivate(b: ByteArray): AsymmetricKeyParameter = guard {
        when (this) {
            X25519 -> X25519PrivateKeyParameters(b, 0)
            ML_KEM_1024 -> MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_1024, b)
            FRODO_1344 -> FrodoPrivateKeyParameters(FrodoParameters.frodokem1344shake, b)
            MCELIECE_6688128 -> CMCEPrivateKeyParameters(CMCEParameters.mceliece6688128r3, b)
        }
    }

    /** Возвращает (шифротекст, общий секрет). */
    fun encapsulate(pub: AsymmetricKeyParameter): Pair<ByteArray, ByteArray> = when (this) {
        X25519 -> {
            // X25519 как KEM: эфемерная пара, шифротекст — эфемерный открытый ключ.
            val eph = generate()
            val ss = ByteArray(32)
            X25519Agreement().apply { init(eph.private) }.calculateAgreement(pub, ss, 0)
            (eph.public as X25519PublicKeyParameters).encoded to ss
        }
        ML_KEM_1024 -> MLKEMGenerator(Prim.rng).generateEncapsulated(pub).let { it.encapsulation to it.secret }
        FRODO_1344 -> FrodoKEMGenerator(Prim.rng).generateEncapsulated(pub).let { it.encapsulation to it.secret }
        MCELIECE_6688128 -> CMCEKEMGenerator(Prim.rng).generateEncapsulated(pub).let { it.encapsulation to it.secret }
    }

    fun decapsulate(priv: AsymmetricKeyParameter, ct: ByteArray): ByteArray = guard {
        when (this) {
            X25519 -> ByteArray(32).also {
                X25519Agreement().apply { init(priv) }.calculateAgreement(X25519PublicKeyParameters(ct, 0), it, 0)
            }
            ML_KEM_1024 -> MLKEMExtractor(priv as MLKEMPrivateKeyParameters).extractSecret(ct)
            FRODO_1344 -> FrodoKEMExtractor(priv as FrodoPrivateKeyParameters).extractSecret(ct)
            MCELIECE_6688128 -> CMCEKEMExtractor(priv as CMCEPrivateKeyParameters).extractSecret(ct)
        }
    }

    companion object {
        fun byId(id: Int) = entries.firstOrNull { it.id == id } ?: throw CitadelException("Неизвестный KEM: $id")
    }
}

/** Схема подписи. */
internal enum class Sig(val id: Int, val title: String) {
    ED25519(1, "Ed25519 (эллиптические кривые)"),
    ML_DSA_87(2, "ML-DSA-87 (решётки, FIPS 204)"),
    SLH_DSA_256F(3, "SLH-DSA-SHA2-256f (только хеш-функции, FIPS 205)"),
    ;

    fun generate(rnd: java.security.SecureRandom = Prim.rng): AsymmetricCipherKeyPair = when (this) {
        ED25519 -> Ed25519KeyPairGenerator().apply { init(Ed25519KeyGenerationParameters(rnd)) }.generateKeyPair()
        ML_DSA_87 -> MLDSAKeyPairGenerator().apply {
            init(MLDSAKeyGenerationParameters(rnd, MLDSAParameters.ml_dsa_87))
        }.generateKeyPair()
        SLH_DSA_256F -> SLHDSAKeyPairGenerator().apply {
            init(SLHDSAKeyGenerationParameters(rnd, SLHDSAParameters.sha2_256f))
        }.generateKeyPair()
    }

    fun encodePublic(k: AsymmetricKeyParameter): ByteArray = when (this) {
        ED25519 -> (k as Ed25519PublicKeyParameters).encoded
        ML_DSA_87 -> (k as MLDSAPublicKeyParameters).encoded
        SLH_DSA_256F -> (k as SLHDSAPublicKeyParameters).encoded
    }

    fun encodePrivate(k: AsymmetricKeyParameter): ByteArray = when (this) {
        ED25519 -> (k as Ed25519PrivateKeyParameters).encoded
        ML_DSA_87 -> (k as MLDSAPrivateKeyParameters).encoded
        SLH_DSA_256F -> (k as SLHDSAPrivateKeyParameters).encoded
    }

    fun decodePublic(b: ByteArray): AsymmetricKeyParameter = guard {
        when (this) {
            ED25519 -> Ed25519PublicKeyParameters(b, 0)
            ML_DSA_87 -> MLDSAPublicKeyParameters(MLDSAParameters.ml_dsa_87, b)
            SLH_DSA_256F -> SLHDSAPublicKeyParameters(SLHDSAParameters.sha2_256f, b)
        }
    }

    fun decodePrivate(b: ByteArray): AsymmetricKeyParameter = guard {
        when (this) {
            ED25519 -> Ed25519PrivateKeyParameters(b, 0)
            ML_DSA_87 -> MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_87, b)
            SLH_DSA_256F -> SLHDSAPrivateKeyParameters(SLHDSAParameters.sha2_256f, b)
        }
    }

    fun sign(priv: AsymmetricKeyParameter, msg: ByteArray): ByteArray = when (this) {
        ED25519 -> Ed25519Signer().run {
            init(true, priv)
            update(msg, 0, msg.size)
            generateSignature()
        }
        ML_DSA_87 -> MLDSASigner().run {
            init(true, ParametersWithRandom(priv, Prim.rng))
            update(msg, 0, msg.size)
            generateSignature()
        }
        SLH_DSA_256F -> SLHDSASigner().run {
            init(true, ParametersWithRandom(priv, Prim.rng))
            generateSignature(msg)
        }
    }

    fun verify(pub: AsymmetricKeyParameter, msg: ByteArray, sig: ByteArray): Boolean = runCatching {
        when (this) {
            ED25519 -> Ed25519Signer().run {
                init(false, pub)
                update(msg, 0, msg.size)
                verifySignature(sig)
            }
            ML_DSA_87 -> MLDSASigner().run {
                init(false, pub)
                update(msg, 0, msg.size)
                verifySignature(sig)
            }
            SLH_DSA_256F -> SLHDSASigner().run {
                init(false, pub)
                verifySignature(msg, sig)
            }
        }
    }.getOrDefault(false)

    companion object {
        fun byId(id: Int) = entries.firstOrNull { it.id == id } ?: throw CitadelException("Неизвестная подпись: $id")
    }
}

private inline fun <T> guard(block: () -> T): T = try {
    block()
} catch (e: CitadelException) {
    throw e
} catch (e: Exception) {
    throw CitadelException("Повреждённый ключ или данные", e)
}

/**
 * Гибридный KEM «четыре замка». Итоговый ключ:
 *   K = KMAC256(ss₁‖…‖ss₄, H(ct₁‖…‖ct₄‖fp)) ⊕ HKDF-SHA512(ss₁‖…‖ss₄, H(ct₁‖…‖ct₄‖fp))
 * В склейку входят все шифротексты и отпечаток ключа получателя — так ключ остаётся
 * секретным, пока стоек хотя бы один из четырёх механизмов (схема-«комбайнер»).
 */
internal object HybridKem {
    val ALL = Kem.entries.toList()

    fun combine(secrets: List<ByteArray>, ciphertexts: List<ByteArray>, recipientFp: ByteArray): ByteArray {
        val ikm = Prim.lp(*secrets.toTypedArray())
        val transcript = Prim.sha3(512, Prim.lp(*ciphertexts.toTypedArray()), recipientFp)
        return Prim.dualKdf(ikm, transcript, "kem-combine", 64).also { ikm.fill(0) }
    }
}

/** Гибридная подпись: подпись верна, только если верны все три. */
internal object HybridSig {
    val ALL = Sig.entries.toList()
}
