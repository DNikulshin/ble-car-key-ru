package ru.dnikulshin.blecarkey;

import java.nio.charset.StandardCharsets;

/**
 * Кодирование команд профиля.
 *
 * Правило: строка только из hex-байтов (например "AA 01 01 55" или "AA010155")
 * отправляется как байты, любая другая строка — как UTF-8 (например "OPEN").
 */
public final class CommandCodec {

    private CommandCodec() {
    }

    public static byte[] encode(String command) {
        if (command == null)
            return null;
        String trimmed = command.trim();
        if (trimmed.isEmpty())
            return null;
        String withoutPrefixes = trimmed.replaceAll("(?i)0x", "");
        if (withoutPrefixes.replaceAll("\\s+", "").matches("(?i)^[0-9a-f]+$")
                && withoutPrefixes.replaceAll("\\s+", "").length() % 2 == 0) {
            return TextUtil.fromHexString(withoutPrefixes);
        }
        return trimmed.getBytes(StandardCharsets.UTF_8);
    }

    public static String describe(String command) {
        byte[] data = encode(command);
        if (data == null)
            return "—";
        if (isHex(command))
            return TextUtil.toHexString(data);
        return "\"" + command.trim() + "\"";
    }

    public static boolean isHex(String command) {
        if (command == null)
            return false;
        String withoutPrefixes = command.trim().replaceAll("(?i)0x", "").replaceAll("\\s+", "");
        return withoutPrefixes.matches("(?i)^[0-9a-f]+$") && withoutPrefixes.length() % 2 == 0;
    }
}
