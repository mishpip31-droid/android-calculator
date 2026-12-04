package citadel

import java.io.File
import kotlin.system.exitProcess

private const val USAGE = """Цитадель 1.0 — гибридное постквантовое шифрование.

Ключи:
  citadel keygen ИМЯ [--no-password]       создать ИМЯ.pub (открытый) и ИМЯ.key (секретный, под паролем)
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
        val FLAGS = setOf("no-password", "mobile")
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
        "fingerprint" -> {
            val (f) = a.pos(1)
            println(PublicKeys.decode(read(f)).fingerprintText)
        }
        "encrypt" -> {
            val (inp, out) = a.pos(2)
            val to = PublicKeys.decode(read(a.need("to")))
            val sender = a.opt("sign")?.let { loadSecret(it) }
            write(out, Citadel.encrypt(read(inp), to, sender))
            println("Зашифровано для ключа ${to.fingerprintText}" + if (sender != null) " и подписано" else "")
        }
        "decrypt" -> {
            val (inp, out) = a.pos(2)
            val me = loadSecret(a.need("key"))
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
            write(out, Citadel.encryptWithPassword(read(inp), pw, strength = strength))
            pw.fill(' ')
            println("Зашифровано по паролю: $out")
        }
        "decrypt-pw" -> {
            val (inp, out) = a.pos(2)
            val pw = password("Пароль: ", confirm = false)
            write(out, Citadel.decryptWithPassword(read(inp), pw))
            pw.fill(' ')
            println("Расшифровано: $out")
        }
        "sign" -> {
            val (f) = a.pos(1)
            val me = loadSecret(a.need("key"))
            write("$f.sig", Citadel.sign(read(f), me))
            println("Подпись: $f.sig")
        }
        "verify" -> {
            val files = a.positional
            if (files.size !in 1..2) throw UsageException("Укажите файл и (необязательно) подпись")
            val sigFile = files.getOrElse(1) { "${files[0]}.sig" }
            val pub = PublicKeys.decode(read(a.need("pub")))
            if (Citadel.verify(read(files[0]), read(sigFile), pub)) {
                println("ПОДПИСЬ ВЕРНА: ключ ${pub.fingerprintText}")
            } else {
                println("ПОДПИСЬ НЕВЕРНА")
                exitProcess(3)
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
            val data = read(f)
            println(Citadel.describe(data))
            if (Format.peekType(data) == Format.PUBLIC_KEY) println(PublicKeys.decode(data).fingerprintText)
        }
        else -> throw UsageException("Неизвестная команда: ${argv[0]}")
    }
}

private fun keygen(a: Args) {
    val (name) = a.pos(1)
    val pw = if (a.has("no-password")) null else password("Пароль для секретного ключа: ", confirm = true)
    println("Создаю ключи: X25519, ML-KEM-1024, FrodoKEM-1344, Classic McEliece, Ed25519, ML-DSA-87, SLH-DSA-256f…")
    val t0 = System.currentTimeMillis()
    val keys = Citadel.generateKeys()
    val secret = keys.encoded
    val stored = if (pw != null) Citadel.encryptWithPassword(secret, pw).also { secret.fill(0) } else secret
    pw?.fill(' ')
    write("$name.pub", keys.publicKeys.encoded)
    write("$name.key", stored)
    println("Готово за ${(System.currentTimeMillis() - t0) / 1000.0} с.")
    println("Открытый ключ:  $name.pub — можно отдавать кому угодно")
    println("Секретный ключ: $name.key — " + if (pw != null) "зашифрован паролем" else "НЕ зашифрован, храните надёжно!")
    println("Отпечаток: ${keys.publicKeys.fingerprintText}")
}

private fun loadSecret(path: String): SecretKeys {
    val data = read(path)
    return when (Format.peekType(data)) {
        Format.SECRET_KEY -> SecretKeys.decode(data)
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

private fun read(path: String): ByteArray {
    val f = File(path)
    if (!f.isFile) throw CitadelException("Нет файла: $path")
    return f.readBytes()
}

private fun write(path: String, data: ByteArray) {
    File(path).writeBytes(data)
}
