// Пример использования Цитадели из Kotlin.
// Подключение: implementation(files("libs/citadel.jar"))

import citadel.Citadel
import citadel.CitadelException
import citadel.PasswordStrength
import citadel.PublicKeys
import citadel.SecretKeys
import citadel.Session
import java.io.File

fun main() {
    // 1. Ключи. Создавайте один раз и храните: McEliece генерируется пару секунд.
    val alice = Citadel.generateKeys()
    val bob = Citadel.generateKeys()

    // Все ключи выводятся из 32-байтного зерна: 24 слова на бумаге — полная резервная копия.
    val words = bob.recoveryWords()
    println("24 слова Боба: ${words.take(3).joinToString(" ")} …")
    println("Восстановление по словам: ${Citadel.keysFromWords(words.joinToString(" ")).publicKeys.fingerprintText == bob.publicKeys.fingerprintText}")

    // Открытый ключ можно отдавать кому угодно; отпечаток сверяйте с владельцем лично.
    File("bob.pub").writeBytes(bob.publicKeys.encoded)
    println("Отпечаток Боба: ${bob.publicKeys.fingerprintText}")

    // Секретный ключ храните только под паролем.
    val password = "длинная фраза-пароль из нескольких слов".toCharArray()
    File("bob.key").writeBytes(Citadel.encryptWithPassword(bob.compactEncoded, password)) // 38 байт под паролем

    // 2. Алиса шифрует и подписывает сообщение для Боба.
    val bobPublic = PublicKeys.decode(File("bob.pub").readBytes())
    val sealed = Citadel.encrypt("Встречаемся в 18:00".toByteArray(), bobPublic, sender = alice)

    // 3. Боб расшифровывает и проверяет, от кого сообщение.
    val bobSecret = SecretKeys.decode(Citadel.decryptWithPassword(File("bob.key").readBytes(), password))
    val result = Citadel.decrypt(sealed, bobSecret)
    println("Текст: ${String(result.message)}")
    println("От Алисы: ${result.signer?.isFrom(alice.publicKeys) == true}")

    // 4. Шифрование по паролю (на телефоне — PasswordStrength.MOBILE).
    val file = Citadel.encryptWithPassword("заметка".toByteArray(), password, strength = PasswordStrength.MOBILE)
    println("По паролю: ${String(Citadel.decryptWithPassword(file, password))}")

    // 5. Подпись документа.
    val contract = "Договор №7".toByteArray()
    val signature = Citadel.sign(contract, alice)
    println("Подпись верна: ${Citadel.verify(contract, signature, alice.publicKeys)}")

    // 6. Разделить секретный ключ на 5 частей, любые 3 восстанавливают его.
    val parts = Citadel.split(bob.encoded, threshold = 3, shares = 5)
    val restored = SecretKeys.decode(Citadel.combine(listOf(parts[0], parts[2], parts[4])))
    println("Ключ восстановлен: ${restored.publicKeys.fingerprintText == bob.publicKeys.fingerprintText}")

    // 7. Переписка со сменой ключа на каждом ходу.
    val start = Session.start(alice, bob.publicKeys, "Привет, это Алиса".toByteArray())
    val aliceChat = start.session                        // packet отправляем Бобу
    val accepted = Session.accept(bob, start.packet)
    println("Боб получил: ${String(accepted.message)}, от Алисы: ${accepted.sender.isFrom(alice.publicKeys)}")
    val bobChat = accepted.session

    val reply = bobChat.encrypt("Привет, Алиса!".toByteArray())
    println("Алиса получила: ${String(aliceChat.decrypt(reply))}")
    val next = aliceChat.encrypt("Как дела?".toByteArray())
    println("Боб получил: ${String(bobChat.decrypt(next))}")

    // Состояние переписки содержит секреты — сохраняем только под паролем.
    File("alice-bob.session").writeBytes(Citadel.encryptWithPassword(aliceChat.encoded, password))
    val restoredChat = Session.restore(Citadel.decryptWithPassword(File("alice-bob.session").readBytes(), password))
    println("Сессия восстановлена: ${restoredChat.peerFingerprintText == bob.publicKeys.fingerprintText}")

    // 8. Любая ошибка — CitadelException.
    try {
        Citadel.decrypt(sealed, alice) // не тот получатель
    } catch (e: CitadelException) {
        println("Ожидаемая ошибка: ${e.message}")
    }
}
