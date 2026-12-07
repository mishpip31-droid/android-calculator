# Цитадель

Гибридное постквантовое шифрование: чтобы прочитать данные, нужно одновременно сломать
**четыре** независимых механизма обмена ключами (эллиптические кривые, решётки, решётки без
структуры, коды Гоппы) и **два** шифра (AES-256 и ChaCha20); чтобы подделать подпись —
**три** схемы (кривые, решётки, хеш-функции). Устройство — в [SPEC.md](SPEC.md).

Все алгоритмы — стандартные, из [Bouncy Castle](https://www.bouncycastle.org/);
своя часть — их соединение.

## Скачать

Всегда последняя версия, одним архивом:

**https://github.com/mishpip31-droid/android-calculator/releases/download/citadel-latest/citadel.zip**

| В архиве | Что это |
|---|---|
| `citadel.jar` | программа и библиотека «всё в одном» (Цитадель + Bouncy Castle + Kotlin) |
| `lib/citadel-lib.jar` | только Цитадель — если в проекте уже есть Kotlin и Bouncy Castle |
| `citadel`, `citadel.bat` | запуск одной командой (Linux/macOS и Windows) |
| `README.md`, `SPEC.md` | эта инструкция и устройство системы |
| `examples/` | готовые примеры на Kotlin и Java |
| `SHA256SUMS.txt`, `VERSION.txt` | контрольные суммы и номер версии |
| `formal/` | формальные модели Tamarin (доказательства — в SPEC.md, раздел 9) |

Нужна Java 17+.

### Проверка подлинности

Каждый выпуск подписан ключом сборки (тремя подписями Цитадели): рядом с архивом лежит
`citadel.zip.sig` — https://github.com/mishpip31-droid/android-calculator/releases/download/citadel-latest/citadel.zip.sig

```bash
citadel verify-release citadel.zip     # проверяет citadel.zip.sig (и citadel.zip.owner.sig, если есть)
citadel release-keys                   # отпечатки ключей выпуска, встроенных в программу
```

Проверяйте новую версию **старой**, уже проверенной программой: ключи выпуска закреплены в ней,
поэтому подмена архива вместе с ключами внутри ничего не даст. В первый раз сверьте отпечаток
ключа сборки с опубликованным здесь и в описании выпуска:

**Ключ сборки (GitHub CI):** `33BD 4952 B42D 5DA5 D112 F8DF 884E A92A 259B 14B2 80EE 3660 0342 D71D 9213 7912`

**Ключ владельца (офлайн):** ещё не выпущен. Когда появится, важные версии будут подписаны и им
(`citadel.zip.owner.sig`) — такую подпись не подделать даже при полном взломе GitHub.

### Воспроизводимая сборка

Архив собирается без меток времени и с закреплёнными контрольными суммами всех зависимостей
(`gradle/verification-metadata.xml`). CI собирает его дважды на разных системах и публикует,
только если результаты совпали побайтно. Проверить самому (номер N — из названия выпуска 1.0.N):

```bash
git checkout <коммит из описания выпуска>
cd citadel && GITHUB_RUN_NUMBER=N ./gradlew bundle   # нужна JDK 17
sha256sum build/distributions/citadel.zip             # совпадёт с SHA-256 в описании выпуска
```

## Сборка из исходников

```bash
./gradlew test        # тесты, официальные векторы RFC 8452 / RFC 8439 / FIPS-197 / BIP39 и фаззинг
FUZZ_ITERATIONS=100000 ./gradlew test --tests citadel.FuzzTest   # долгий фаззинг
tamarin-prover --prove formal/citadel_init.spthy                  # формальные модели (нужен Tamarin)
tamarin-prover --prove formal/citadel_ratchet.spthy
tamarin-prover --prove formal/citadel_bundle.spthy
tamarin-prover --prove formal/citadel_chain.spthy
./gradlew bundle      # build/distributions/citadel.zip — архив как выше
```

## Командная строка

```bash
./citadel --help                             # Windows: citadel --help

citadel keygen alice --words                 # alice.pub (отдать людям) + alice.key (164 байта, под паролем)
                                             # и 24 слова — запишите на бумагу
citadel words alice.key                      # показать 24 слова позже
citadel restore alice                        # восстановить все ключи по 24 словам
citadel keygen alice --honey                 # «медовый» замок: неверный пароль не выдаёт ошибку
citadel fingerprint alice.pub                # отпечаток — сверьте с владельцем лично

citadel encrypt --to bob.pub --sign alice.key secret.txt secret.ctdl
citadel decrypt --key bob.key secret.ctdl secret.txt

citadel encrypt --to bob.pub video.mp4 video.ctdl   # файлы любого размера: потоково, память не растёт
citadel encrypt-pw photo.jpg photo.ctdl      # по паролю (Argon2id, 1 ГиБ памяти)
citadel decrypt-pw photo.ctdl photo.jpg

citadel sign --key alice.key contract.pdf    # contract.pdf.sig
citadel verify --pub alice.pub contract.pdf

citadel split --threshold 3 --shares 5 alice.key   # любые 3 части из 5 восстановят ключ
citadel combine alice.key alice.key.share1 alice.key.share4 alice.key.share5
```

Пароль вводится с клавиатуры, для скриптов — переменная `CITADEL_PASSWORD`.
Без `--sign` файлы шифруются потоково (проверено: 300 МБ при 64 МБ памяти, ~60 МБ/с);
расшифровка пишет во временный файл и сохраняет результат только если весь файл цел.

## Библиотека (Kotlin / Java, в том числе Android)

Подключение — положите jar в папку `libs/` проекта:

```kotlin
dependencies {
    implementation(files("libs/citadel.jar"))          // всё в одном
    // или для Android (чтобы не было двух Kotlin):
    // implementation(files("libs/citadel-lib.jar"))
    // implementation("org.bouncycastle:bcprov-jdk18on:1.84")
}
```

Kotlin (полный пример — `examples/kotlin/Example.kt`):

```kotlin
val bob = Citadel.generateKeys()                       // SecretKeys
bob.recoveryWords()                                    // 24 слова — бумажная копия всех ключей
Citadel.keysFromWords("still math horror …")           // те же ключи по словам
bob.compactEncoded                                     // 38 байт вместо ~1 МБ (хранить под паролем)
Citadel.honeyLock(bob, password)                       // медовый замок: неверный пароль → чужие ключи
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

### Переписка со сменой ключа на каждом ходу

```kotlin
val start = Session.start(alice, bobPublic, "Привет".toByteArray())  // start.packet → Бобу
val accepted = Session.accept(bob, start.packet)                       // Боб
accepted.sender.isFrom(alicePublic)                                    // точно от Алисы

val reply = accepted.session.encrypt("И тебе привет".toByteArray())    // Боб → Алиса
start.session.decrypt(reply)

// Состояние — секрет: сохраняйте только под паролем
val saved = Citadel.encryptWithPassword(start.session.encoded, password)
val chat = Session.restore(Citadel.decryptWithPassword(saved, password))
```

**Фиксированный размер сообщений.** Если длина сообщения чувствительна, обе стороны могут
использовать одинаковый размер тела для всех обычных пакетов сеанса. Например, при 4096 байтах
короткое «да» и сообщение на 3 КБ дадут пакеты одинакового размера. Из 4096 байт 4 занимает
зашифрованное поле длины, поэтому максимальный размер сообщения — 4092 байта.

```kotlin
val packet = accepted.session.encryptPadded("да".toByteArray(), 4096)
val text = start.session.decrypt(packet)
```

Это защищает от сравнения размеров этих пакетов. Время и частота отправки остаются видны,
а короткие сообщения занимают больше трафика.

**Предварительные ключи** — прямая секретность уже у первого сообщения (как PQXDH в Signal):

```kotlin
// Боб — один раз: хранилище (секретно) и публичный набор, подписанный тремя подписями
val store = PrekeyStore.create(bob, oneTime = 100)
val bundle = store.bundle(bob)                        // bundle.encoded — опубликовать
// Алиса начинает переписку с набором Боба
val start = Session.start(alice, bobPublic, "Привет".toByteArray(), PrekeyBundle.decode(bundleFile))
// Боб принимает — одноразовый ключ уничтожается; сохраните store (под паролем)
val accepted = Session.accept(bob, start.packet, store)
store.rotateSigned()                                  // время от времени
```

* Каждое сообщение — свой ключ, он сразу стирается: украденный сегодня ключ не откроет вчерашнее.
* На каждом ходу — новый обмен X25519 + ML-KEM-1024: после кражи состояния защита восстанавливается сама.
* Начальный секрет — из четырёх замков, и все следующие ключи выводятся из него.
* Потерянные и переставленные сообщения читаются, повтор отвергается, испорченное сообщение не ломает сессию.
* Заголовки зашифрованы и одного размера. По умолчанию текст выравнивается по 256 байт,
  поэтому размер пакета показывает диапазон возможных длин.
* Сообщение переписки весит ~4,5 КБ + текст (блоками по 256 байт).

Java (полный пример — `examples/java/Example.java`, вызовы те же):

```java
SecretKeys bob = Citadel.generateKeys();
byte[] sealed = Citadel.encrypt(data, bob.getPublicKeys());
byte[] back = Citadel.decrypt(sealed, bob).getMessage();
```

Запустить Java-пример без сборки проекта:

```bash
cd examples/java
javac -cp ../../citadel.jar Example.java
java -cp ../../citadel.jar:. Example          # Windows: -cp ..\..\citadel.jar;.
```

Большие файлы — потоком (память не растёт):

```kotlin
File("video.mp4").inputStream().use { input ->
    File("video.ctdl").outputStream().use { CitadelStream.encrypt(input, File("video.mp4").length(), it, bobPublic) }
}
File("video.ctdl").inputStream().use { CitadelStream.decrypt(it, File("video.mp4").outputStream(), bob) }
Citadel.sign(File("video.mp4").inputStream(), alice)          // подпись потоком
// На телефоне ограничьте память пароля: decryptWithPassword(..., maxMemoryKiB = 256 * 1024)
```

Любая ошибка (неверный ключ или пароль, изменённые данные, неверная подпись) — `CitadelException`.
На телефонах используйте `PasswordStrength.MOBILE` (256 МиБ вместо 1 ГиБ).

## Размеры и скорость

| | |
|---|---|
| Открытый ключ | ~1 МБ (из-за Classic McEliece) |
| Секретный ключ | 38 байт (зерно), 164 байта под паролем, или 24 слова на бумаге |
| Зашифрованное сообщение | +~24 КБ к данным, с подписью +~83 КБ |
| Отдельная подпись | ~55 КБ |
| Сообщение переписки | ~4,5 КБ + текст блоками по 256 байт |
| Создание ключей | 1–2 с |
| Шифрование / расшифровка | доли секунды |
| Пароль (Argon2id 1 ГиБ) | ~4–5 с — так и задумано: каждая попытка подбора столь же дорога |

## Честно о пределах

Цитадель защищает данные в пути и в хранилище. Она не спасёт, если заражено само устройство
или пароль подсмотрен. Начало переписки и смена ключей на каждом ходу формально доказаны в Tamarin
(SPEC.md, раздел 9). Независимого аудита
пока не было; ограничения версии 1 — в
[SPEC.md](SPEC.md#10-ограничения-версии-1).
