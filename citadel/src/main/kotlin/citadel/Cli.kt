package citadel

import java.io.File
import kotlin.system.exitProcess

private const val USAGE = """Цитадель 1.0 — гибридное постквантовое шифрование.

Ключи:
  citadel keygen ИМЯ [--words] [--honey] [--no-password]
                                           создать ИМЯ.pub (открытый) и ИМЯ.key (секретный, 32 байта под паролем)
                                           --words  сразу показать 24 слова для резервной копии
                                           --honey  «медовый» замок: неверный пароль не выдаёт ошибку
  citadel words МОЙ.key                    показать 24 слова (запишите на бумагу)
  citadel restore ИМЯ [--honey]            восстановить ключи по 24 словам
  citadel fingerprint ИМЯ.pub              показать отпечаток ключа (сверьте с владельцем)

Шифрование по ключу:
  citadel encrypt --to ИМЯ.pub [--sign МОЙ.key] ВХОД ВЫХОД
  citadel decrypt --key МОЙ.key ВХОД ВЫХОД

Шифрование по паролю:
  citadel encrypt-pw [--mobile] ВХОД ВЫХОД
  citadel decrypt-pw ВХОД ВЫХОД

Подпись:
  citadel sign --key МОЙ.key ФАЙЛ          создаст ФАЙЛ.sig
  citadel verify --pub ИМЯ.pub ФАЙЛ [ФАЙЛ.sig]

Разделение секрета (Шамир):
  citadel split --threshold K --shares N ФАЙЛ      создаст ФАЙЛ.share1 … ФАЙЛ.shareN
  citadel combine ВЫХОД ЧАСТЬ1 ЧАСТЬ2 …

Проверка скачанной Цитадели:
  citadel verify-release citadel.zip       проверить подписи выпуска (citadel.zip.sig, citadel.zip.owner.sig)
  citadel release-keys                     отпечатки ключей выпуска, встроенных в эту программу
  citadel sign-release --key ВЛАДЕЛЕЦ.key citadel.zip
                                           подпись выпуска ключом владельца → citadel.zip.owner.sig

  citadel info ФАЙЛ                        что это за файл

Пароль вводится с клавиатуры; для скриптов можно задать переменную CITADEL_PASSWORD."""

fun main(args: Array<String>) {
    // Русский текст в терминале: вывод всегда в UTF-8, независимо от настроек системы.
    System.setOut(java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8"))
    System.setErr(java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.err), true, "UTF-8"))
    try {
        run(args.toList())
    } catch (e: CitadelException) {
        System.err.println("Ошибка: ${e.message}")
        exitProcess(1)
    } catch (e: UsageException) {
        System.err.println(e.message)
        System.err.println()
        System.err.println(USAGE)
        exitProcess(2)
    } catch (e: java.io.IOException) {
        System.err.println("Ошибка файла: ${e.message}")
        exitProcess(1)
    }
}

private class UsageException(message: String) : Exception(message)

private class Args(list: List<String>) {
    private val options = HashMap<String, String?>()
    val positional = ArrayList<String>()

    init {
        var i = 0
        while (i < list.size) {
            val a = list[i]
            if (a.startsWith("--")) {
                val name = a.removePrefix("--")
                if (name in FLAGS) {
                    options[name] = null
                } else {
                    if (i + 1 >= list.size) throw UsageException("Не указано значение для $a")
                    options[name] = list[++i]
                }
            } else {
                positional += a
            }
            i++
        }
    }

    fun opt(name: String) = options[name]
    fun has(name: String) = options.containsKey(name)
    fun need(name: String) = opt(name) ?: throw UsageException("Нужен параметр --$name")
    fun pos(count: Int): List<String> {
        if (positional.size != count) throw UsageException("Ожидается файлов: $count, указано: ${positional.size}")
        return positional
    }

    companion object {
        val FLAGS = setOf("no-password", "mobile", "words", "honey")
    }
}

private fun run(argv: List<String>) {
    if (argv.isEmpty() || argv[0] in setOf("-h", "--help", "help")) {
        println(USAGE)
        return
    }
    val a = Args(argv.drop(1))
    when (argv[0]) {
        "keygen" -> keygen(a)
        "words" -> {
            val (f) = a.pos(1)
            val keys = loadSecret(f)
            printWords(keys)
        }
        "restore" -> restore(a)
        "fingerprint" -> {
            val (f) = a.pos(1)
            println(PublicKeys.decode(read(f)).fingerprintText)
        }
        "encrypt" -> {
            val (inp, out) = a.pos(2)
            val to = PublicKeys.decode(read(a.need("to")))
            val sender = a.opt("sign")?.let { loadSecret(it) }
            if (sender == null) {
                // Потоково: файл любого размера при постоянном расходе памяти.
                val f = existing(inp)
                streamTo(out) { o -> f.inputStream().buffered().use { CitadelStream.encrypt(it, f.length(), o, to) } }
            } else {
                if (existing(inp).length() > MAX_IN_MEMORY) {
                    throw CitadelException("С --sign файл до 256 МБ; большие файлы шифруйте без --sign и подписывайте отдельно (sign)")
                }
                write(out, Citadel.encrypt(read(inp), to, sender))
            }
            println("Зашифровано для ключа ${to.fingerprintText}" + if (sender != null) " и подписано" else "")
        }
        "decrypt" -> {
            val (inp, out) = a.pos(2)
            val me = loadSecret(a.need("key"))
            if (typeOf(inp) == Format.STREAM_SEALED) {
                streamTo(out) { o -> existing(inp).inputStream().buffered().use { CitadelStream.decrypt(it, o, me) } }
                println("Расшифровано: $out")
                println("Файл не подписан внутри; подлинность проверяйте отдельной подписью (verify).")
                return
            }
            val d = Citadel.decrypt(read(inp), me)
            write(out, d.message)
            println("Расшифровано: $out")
            if (d.signer != null) {
                println("Подписано ключом ${d.signer.fingerprintText} — все три подписи верны.")
                println("Сверьте этот отпечаток с отправителем.")
            } else {
                println("Сообщение не подписано: отправитель неизвестен.")
            }
        }
        "encrypt-pw" -> {
            val (inp, out) = a.pos(2)
            val pw = password("Пароль: ", confirm = true)
            val strength = if (a.has("mobile")) PasswordStrength.MOBILE else PasswordStrength.STRONG
            val f = existing(inp)
            streamTo(out) { o ->
                f.inputStream().buffered().use { CitadelStream.encryptWithPassword(it, f.length(), o, pw, strength = strength) }
            }
            pw.fill(' ')
            println("Зашифровано по паролю: $out")
        }
        "decrypt-pw" -> {
            val (inp, out) = a.pos(2)
            val pw = password("Пароль: ", confirm = false)
            if (typeOf(inp) == Format.STREAM_PASSWORD) {
                streamTo(out) { o -> existing(inp).inputStream().buffered().use { CitadelStream.decryptWithPassword(it, o, pw) } }
            } else {
                write(out, Citadel.decryptWithPassword(read(inp), pw))
            }
            pw.fill(' ')
            println("Расшифровано: $out")
        }
        "sign" -> {
            val (f) = a.pos(1)
            val me = loadSecret(a.need("key"))
            write("$f.sig", existing(f).inputStream().buffered().use { Citadel.sign(it, me) })
            println("Подпись: $f.sig")
        }
        "verify" -> {
            val files = a.positional
            if (files.size !in 1..2) throw UsageException("Укажите файл и (необязательно) подпись")
            val sigFile = files.getOrElse(1) { "${files[0]}.sig" }
            val pub = PublicKeys.decode(read(a.need("pub")))
            val ok = existing(files[0]).inputStream().buffered().use { Citadel.verify(it, read(sigFile), pub) }
            if (ok) {
                println("ПОДПИСЬ ВЕРНА: ключ ${pub.fingerprintText}")
            } else {
                println("ПОДПИСЬ НЕВЕРНА")
                exitProcess(3)
            }
        }
        "verify-release" -> verifyRelease(a)
        "sign-release" -> {
            val (f) = a.pos(1)
            val me = loadSecret(a.need("key"))
            val fp = me.publicKeys.fingerprintText
            if (Release.OWNER.fingerprint.isNotEmpty() && fp != Release.OWNER.fingerprint) {
                throw CitadelException("Это не ключ владельца (отпечаток $fp)")
            }
            val out = f + Release.OWNER.sigSuffix
            write(out, existing(f).inputStream().buffered().use { Citadel.sign(it, me) })
            println("Подпись владельца: $out (ключ $fp)")
        }
        "release-keys" -> {
            for (k in Release.ALL) {
                println("${k.title}: " + (k.fingerprint.ifEmpty { "ещё не выпущен" }))
            }
        }
        "split" -> {
            val (f) = a.pos(1)
            val k = a.need("threshold").toIntOrNull() ?: throw UsageException("--threshold — число")
            val n = a.need("shares").toIntOrNull() ?: throw UsageException("--shares — число")
            Citadel.split(read(f), k, n).forEachIndexed { i, s -> write("$f.share${i + 1}", s) }
            println("Создано $n частей; для восстановления нужны любые $k.")
        }
        "combine" -> {
            if (a.positional.size < 3) throw UsageException("Укажите выходной файл и части")
            write(a.positional[0], Citadel.combine(a.positional.drop(1).map(::read)))
            println("Восстановлено: ${a.positional[0]}")
        }
        "info" -> {
            val (f) = a.pos(1)
            // Только заголовок: файл может быть любого размера.
            val type = typeOf(f)
            println(Format.typeName(type))
            if (type == Format.PUBLIC_KEY) println(PublicKeys.decode(read(f)).fingerprintText)
        }
        else -> throw UsageException("Неизвестная команда: ${argv[0]}")
    }
}

private fun verifyRelease(a: Args) {
    val (f) = a.pos(1)
    val checks = Release.verify(existing(f))
    for (c in checks) {
        val line = when (c.status) {
            Release.Status.VALID -> "ВЕРНА"
            Release.Status.INVALID -> "НЕВЕРНА!"
            Release.Status.MISSING -> "нет файла ${f}${c.key.sigSuffix}"
            Release.Status.NO_KEY -> "ключ ещё не выпущен"
        }
        println("Подпись — ${c.key.title}: $line")
    }
    val valid = checks.count { it.status == Release.Status.VALID }
    when {
        checks.any { it.status == Release.Status.INVALID } -> {
            println("ВНИМАНИЕ: файл изменён или подделан. Не запускайте его.")
            exitProcess(3)
        }
        valid == 0 -> {
            println("Подписей выпуска нет — подлинность не подтверждена.")
            exitProcess(3)
        }
        else -> {
            val total = checks.count { it.status != Release.Status.NO_KEY }
            println("ПОДЛИННЫЙ ВЫПУСК: верных подписей $valid из $total.")
        }
    }
}

private fun keygen(a: Args) {
    val (name) = a.pos(1)
    val pw = if (a.has("no-password")) null else password("Пароль для секретного ключа: ", confirm = true)
    println("Создаю ключи: X25519, ML-KEM-1024, FrodoKEM-1344, Classic McEliece, Ed25519, ML-DSA-87, SLH-DSA-256f…")
    val t0 = System.currentTimeMillis()
    val keys = Citadel.generateKeys()
    saveKeys(name, keys, pw, a.has("honey"))
    println("Готово за ${(System.currentTimeMillis() - t0) / 1000.0} с.")
    if (a.has("words")) printWords(keys) else println("Резервная копия на бумаге: citadel words $name.key")
}

private fun saveKeys(name: String, keys: SecretKeys, pw: CharArray?, honey: Boolean) {
    val stored = when {
        pw == null -> keys.compactEncoded
        honey -> Citadel.honeyLock(keys, pw)
        else -> Citadel.encryptWithPassword(keys.compactEncoded, pw)
    }
    pw?.fill(' ')
    write("$name.pub", keys.publicKeys.encoded)
    write("$name.key", stored)
    println("Открытый ключ:  $name.pub — можно отдавать кому угодно")
    println(
        "Секретный ключ: $name.key — " + when {
            pw == null -> "НЕ зашифрован, храните надёжно!"
            honey -> "под медовым замком: неверный пароль не выдаст ошибку, а даст чужие ключи"
            else -> "зашифрован паролем"
        },
    )
    println("Отпечаток: ${keys.publicKeys.fingerprintText}")
    if (honey) println("Запомните начало отпечатка (${keys.publicKeys.fingerprintText.take(9)}) — по нему вы узнаете свой ключ.")
}

private fun printWords(keys: SecretKeys) {
    val w = keys.recoveryWords()
    println()
    println("24 СЛОВА — ПОЛНАЯ КОПИЯ ВСЕХ КЛЮЧЕЙ. Запишите на бумагу, никому не показывайте, не фотографируйте:")
    w.chunked(6).forEachIndexed { row, ws ->
        println(ws.mapIndexed { i, x -> "%2d. %-9s".format(row * 6 + i + 1, x) }.joinToString(" "))
    }
    println()
}

private fun restore(a: Args) {
    val (name) = a.pos(1)
    val phrase = System.getenv("CITADEL_WORDS") ?: run {
        val console = System.console() ?: throw CitadelException("Нет терминала: задайте CITADEL_WORDS")
        println("Введите 24 слова через пробел:")
        console.readLine() ?: throw CitadelException("Слова не введены")
    }
    println("Восстанавливаю ключи…")
    val keys = Citadel.keysFromWords(phrase)
    val pw = if (a.has("no-password")) null else password("Новый пароль для секретного ключа: ", confirm = true)
    saveKeys(name, keys, pw, a.has("honey"))
}

private fun loadSecret(path: String): SecretKeys {
    val data = read(path)
    return when (Format.peekType(data)) {
        Format.SECRET_KEY, Format.SEED_KEY -> SecretKeys.decode(data)
        Format.HONEY_SEED -> {
            val pw = password("Пароль от $path: ", confirm = false)
            Citadel.honeyUnlock(data, pw).also {
                pw.fill(' ')
                System.err.println("Ключ с отпечатком ${it.publicKeys.fingerprintText.take(19)}… — убедитесь, что это ваш.")
            }
        }
        Format.PASSWORD -> {
            val pw = password("Пароль от $path: ", confirm = false)
            SecretKeys.decode(Citadel.decryptWithPassword(data, pw)).also { pw.fill(' ') }
        }
        else -> throw CitadelException("$path — не секретный ключ")
    }
}

private fun password(prompt: String, confirm: Boolean): CharArray {
    System.getenv("CITADEL_PASSWORD")?.let { return it.toCharArray() }
    val console = System.console() ?: throw CitadelException("Нет терминала для ввода пароля: задайте CITADEL_PASSWORD")
    val pw = console.readPassword(prompt) ?: throw CitadelException("Пароль не введён")
    if (pw.isEmpty()) throw CitadelException("Пустой пароль")
    if (confirm) {
        val again = console.readPassword("Ещё раз: ")
        if (again == null || !again.contentEquals(pw)) throw CitadelException("Пароли не совпадают")
        again.fill(' ')
        if (pw.size < 12) System.err.println("Внимание: пароль короче 12 символов — лучше фраза из нескольких слов.")
    }
    return pw
}

private const val MAX_IN_MEMORY = 256L shl 20

private fun existing(path: String): File {
    val f = File(path)
    if (!f.isFile) throw CitadelException("Нет файла: $path")
    return f
}

private fun typeOf(path: String): Int {
    val head = existing(path).inputStream().use { it.readNBytes(6) }
    return Format.peekType(head)
}

/** Пишет во временный файл и переименовывает только при успехе — недорасшифрованный файл не останется. */
private fun streamTo(path: String, block: (java.io.OutputStream) -> Unit) {
    val target = File(path)
    val tmp = File(target.absoluteFile.parentFile, ".${target.name}.citadel-tmp")
    try {
        tmp.outputStream().buffered().use(block)
        java.nio.file.Files.move(
            tmp.toPath(), target.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
        )
    } finally {
        tmp.delete()
    }
}

private fun read(path: String): ByteArray {
    val f = File(path)
    if (!f.isFile) throw CitadelException("Нет файла: $path")
    return f.readBytes()
}

private fun write(path: String, data: ByteArray) {
    File(path).writeBytes(data)
}
