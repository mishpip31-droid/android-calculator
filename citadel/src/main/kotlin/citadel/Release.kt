package citadel

import java.io.File

/**
 * Проверка выпусков Цитадели: архив подписан ключами выпуска, встроенными в программу.
 *
 * * Ключ CI («ci») — им сборка на GitHub подписывает каждый выпуск автоматически (ФАЙЛ.sig).
 * * Ключ владельца («owner») — хранится только у владельца, офлайн; им он вручную подписывает
 *   выпуски (ФАЙЛ.owner.sig). Даже полный взлом GitHub не даёт подделать эту подпись.
 *
 * Отпечатки закреплены в коде: проверяет та копия программы, которой вы уже доверяете,
 * поэтому подмена архива вместе с ключами внутри него ничего не даёт.
 */
object Release {
    class Key(val name: String, val title: String, val fingerprint: String, val sigSuffix: String) {
        /** Открытый ключ из ресурсов программы; null — ключ ещё не выпущен в этой версии. */
        val publicKeys: PublicKeys? by lazy {
            Release::class.java.getResourceAsStream("/citadel/release/$name.pub")?.use { PublicKeys.decode(it.readBytes()) }
        }
    }

    @JvmField
    val CI = Key("ci", "ключ сборки (GitHub CI)",
        "33BD 4952 B42D 5DA5 D112 F8DF 884E A92A 259B 14B2 80EE 3660 0342 D71D 9213 7912", ".sig")

    /** Ключ владельца: появится, когда владелец создаст его у себя и опубликует открытую часть. */
    @JvmField
    val OWNER = Key("owner", "ключ владельца (офлайн)", "", ".owner.sig")

    @JvmStatic
    val ALL = listOf(CI, OWNER)

    enum class Status { VALID, INVALID, MISSING, NO_KEY }

    class Check(val key: Key, val status: Status)

    /**
     * Проверяет подписи выпуска рядом с файлом: ФАЙЛ.sig (CI) и ФАЙЛ.owner.sig (владелец).
     * Ключ, встроенный в программу, обязан совпасть с закреплённым отпечатком.
     */
    @JvmStatic
    fun verify(file: File): List<Check> = ALL.map { key ->
        val pub = key.publicKeys
        val sigFile = File(file.path + key.sigSuffix)
        when {
            pub == null || key.fingerprint.isEmpty() -> Check(key, Status.NO_KEY)
            pub.fingerprintText != key.fingerprint ->
                throw CitadelException("Встроенный ключ «${key.name}» не совпадает с закреплённым отпечатком — программа повреждена")
            !sigFile.isFile -> Check(key, Status.MISSING)
            else -> {
                val ok = file.inputStream().buffered().use { Citadel.verify(it, sigFile.readBytes(), pub) }
                Check(key, if (ok) Status.VALID else Status.INVALID)
            }
        }
    }
}
