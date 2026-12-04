# Цитадель

Гибридное постквантовое шифрование: чтобы прочитать данные, нужно одновременно сломать
**четыре** независимых механизма обмена ключами (эллиптические кривые, решётки, решётки без
структуры, коды Гоппы) и **два** шифра (AES-256 и ChaCha20); чтобы подделать подпись —
**три** схемы (кривые, решётки, хеш-функции). Устройство — в [SPEC.md](SPEC.md).

Все алгоритмы — стандартные, из [Bouncy Castle](https://www.bouncycastle.org/);
своя часть — их соединение.

## Сборка

```bash
./gradlew test        # тесты, включая официальные векторы RFC 8452 / RFC 8439 / FIPS-197
./gradlew fatJar      # build/libs/citadel.jar — всё в одном файле
```

Нужна Java 17+.

## Командная строка

```bash
alias citadel='java -Xmx3g -jar build/libs/citadel.jar'

citadel keygen alice                         # alice.pub (отдать людям) + alice.key (под паролем)
citadel fingerprint alice.pub                # отпечаток — сверьте с владельцем лично

citadel encrypt --to bob.pub --sign alice.key secret.txt secret.ctdl
citadel decrypt --key bob.key secret.ctdl secret.txt

citadel encrypt-pw photo.jpg photo.ctdl      # по паролю (Argon2id, 1 ГиБ памяти)
citadel decrypt-pw photo.ctdl photo.jpg

citadel sign --key alice.key contract.pdf    # contract.pdf.sig
citadel verify --pub alice.pub contract.pdf

citadel split --threshold 3 --shares 5 alice.key   # любые 3 части из 5 восстановят ключ
citadel combine alice.key alice.key.share1 alice.key.share4 alice.key.share5
```

Пароль вводится с клавиатуры, для скриптов — переменная `CITADEL_PASSWORD`.

## Библиотека (Kotlin / Java, в том числе Android)

```kotlin
val bob = Citadel.generateKeys()                       // SecretKeys
val pub: PublicKeys = bob.publicKeys                   // pub.encoded — отдать отправителю

val sealed = Citadel.encrypt("привет".toByteArray(), pub, sender = alice)
val result = Citadel.decrypt(sealed, bob)
result.message                                         // данные
result.signer?.isFrom(alicePublic)                     // кто подписал

val file = Citadel.encryptWithPassword(data, password, pepper = keystoreSecret)
val back = Citadel.decryptWithPassword(file, password, pepper = keystoreSecret)

val sig = Citadel.sign(data, alice)
Citadel.verify(data, sig, alice.publicKeys)

val parts = Citadel.split(secret, threshold = 3, shares = 5)
val again = Citadel.combine(parts.take(3))
```

Любая ошибка (неверный ключ или пароль, изменённые данные, неверная подпись) — `CitadelException`.

## Размеры и скорость

| | |
|---|---|
| Открытый ключ | ~1 МБ (из-за Classic McEliece) |
| Зашифрованное сообщение | +~24 КБ к данным, с подписью +~83 КБ |
| Отдельная подпись | ~55 КБ |
| Создание ключей | 1–2 с |
| Шифрование / расшифровка | доли секунды |
| Пароль (Argon2id 1 ГиБ) | ~4–5 с — так и задумано: каждая попытка подбора столь же дорога |

## Честно о пределах

Цитадель защищает данные в пути и в хранилище. Она не спасёт, если заражено само устройство
или пароль подсмотрен. Независимого аудита пока не было; ограничения версии 1 — в
[SPEC.md](SPEC.md#8-ограничения-версии-1).
