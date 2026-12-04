// Пример использования Цитадели из Java.
// Подключение (Gradle): implementation(files("libs/citadel.jar"))
// Запуск без сборки: javac -cp citadel.jar Example.java && java -cp citadel.jar:. Example

import citadel.Citadel;
import citadel.CitadelException;
import citadel.Decrypted;
import citadel.PasswordStrength;
import citadel.PublicKeys;
import citadel.SecretKeys;
import java.nio.charset.StandardCharsets;
import java.util.List;

public class Example {
    public static void main(String[] args) throws CitadelException {
        // 1. Ключи
        SecretKeys alice = Citadel.generateKeys();
        SecretKeys bob = Citadel.generateKeys();
        System.out.println("Отпечаток Боба: " + bob.getPublicKeys().getFingerprintText());

        // 2. Шифрование с подписью для Боба
        PublicKeys bobPublic = PublicKeys.decode(bob.getPublicKeys().getEncoded());
        byte[] sealed = Citadel.encrypt("Встречаемся в 18:00".getBytes(StandardCharsets.UTF_8), bobPublic, alice);

        // 3. Расшифровка
        Decrypted result = Citadel.decrypt(sealed, bob);
        System.out.println("Текст: " + new String(result.getMessage(), StandardCharsets.UTF_8));
        System.out.println("От Алисы: " + (result.getSigner() != null && result.getSigner().isFrom(alice.getPublicKeys())));

        // 4. По паролю
        char[] password = "длинная фраза-пароль".toCharArray();
        byte[] file = Citadel.encryptWithPassword("заметка".getBytes(StandardCharsets.UTF_8), password, null, PasswordStrength.MOBILE);
        System.out.println("По паролю: " + new String(Citadel.decryptWithPassword(file, password), StandardCharsets.UTF_8));

        // 5. Подпись
        byte[] contract = "Договор №7".getBytes(StandardCharsets.UTF_8);
        byte[] signature = Citadel.sign(contract, alice);
        System.out.println("Подпись верна: " + Citadel.verify(contract, signature, alice.getPublicKeys()));

        // 6. Разделение ключа 3 из 5
        List<byte[]> parts = Citadel.split(bob.getEncoded(), 3, 5);
        byte[] restored = Citadel.combine(List.of(parts.get(0), parts.get(2), parts.get(4)));
        System.out.println("Ключ восстановлен: " + java.util.Arrays.equals(restored, bob.getEncoded()));

        // 7. Ошибки — CitadelException
        try {
            Citadel.decrypt(sealed, alice);
        } catch (CitadelException e) {
            System.out.println("Ожидаемая ошибка: " + e.getMessage());
        }
    }
}
