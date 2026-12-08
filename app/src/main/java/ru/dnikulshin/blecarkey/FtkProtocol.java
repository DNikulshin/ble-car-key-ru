package ru.dnikulshin.blecarkey;

import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * Протокол FTK — блоки бесключевого доступа, которые продаются с приложением redriverbear
 * (у нас встречаются под именами вроде Takara APP/402 / SMART BT Control).
 *
 * Реализация перенесена с открытого проекта BtCarKey (GPL-3.0, Simone Luconi),
 * описание протокола — PROTOCOL.md в https://github.com/simoneluconi/BtCarKey
 *
 * Кадр: 16-байтовый заголовок (все поля little-endian) + payload.
 * | off | поле |
 * |-----|------|
 * | 0   | magic: 55 AA (телефон → блок), AA 55 (блок → телефон) |
 * | 2   | version (0) |
 * | 3   | type (младший nibble) / channel (старший nibble) |
 * | 4   | sequence id, ответ повторяет его |
 * | 6   | cmd |
 * | 8   | key (подкоманда) |
 * | 10  | длина payload |
 * | 12  | контрольная сумма payload (сумма байт, 16 бит) |
 * | 14  | контрольная сумма заголовка (сумма байт 0..13) |
 *
 * Класс намеренно не использует android.* — его можно прогнать обычным JDK.
 */
public final class FtkProtocol {

    public static final String TRANSPORT_UART = "uart";
    public static final String TRANSPORT_FTK = "ftk";

    public static final UUID SERVICE = UUID.fromString("8849a9d0-d75f-0c8c-2348-de2d580f2f24");
    /** Одна характеристика на оба направления: запись без ответа + уведомления. */
    public static final UUID DATA = UUID.fromString("8849a9d1-d75f-0c8c-2348-de2d580f2f24");
    /** Manufacturer Specific Data: company id блока, 6 байт payload — серийный номер. */
    public static final int COMPANY_ID = 0xF715;
    public static final int MTU = 247;

    public static final int CMD_PING = 1;
    public static final int CMD_INFO_SYNC = 2;
    public static final int CMD_INFO_REPORT = 3;
    public static final int CMD_SYSTEM_CTRL = 4;
    public static final int CMD_FLASH_OPT = 5;
    public static final int CMD_AUTH = 6;
    public static final int CMD_SYSTEM_CFG = 7;

    public static final int AUTH_HELLO = 0;
    public static final int AUTH_SET_KEY = 1;
    public static final int AUTH_VERIFY_KEY = 2;
    public static final int AUTH_UNBIND = 3;

    public static final int CTRL_UNLOCK = 100;
    public static final int CTRL_LOCK = 101;
    public static final int CTRL_TRUNK = 115;
    public static final int CTRL_REMOTE_START = 106;
    public static final int CTRL_DROP_WINDOWS = 114;

    public static final int HEADER_SIZE = 16;
    public static final int KEY_SIZE = 16;

    public static final int TYPE_REQUEST = 0;
    public static final int TYPE_RESPONSE = 1;
    public static final int TYPE_REQUEST_NO_ANSWER = 2;
    public static final int TYPE_REPORT = 3;

    private FtkProtocol() {
    }

    /** Один разобранный кадр. */
    public static final class Frame {
        public final int type;
        public final int channel;
        public final int seq;
        public final int cmd;
        public final int key;
        public final byte[] payload;
        public final boolean checksumsOk;

        Frame(int type, int channel, int seq, int cmd, int key, byte[] payload, boolean checksumsOk) {
            this.type = type;
            this.channel = channel;
            this.seq = seq;
            this.cmd = cmd;
            this.key = key;
            this.payload = payload;
            this.checksumsOk = checksumsOk;
        }

        /** uint32 errorCode из первых 4 байт ответа, -1 если payload короче. */
        public long errorCode() {
            if (payload.length < 4)
                return -1L;
            return (payload[0] & 0xFFL)
                    | ((payload[1] & 0xFFL) << 8)
                    | ((payload[2] & 0xFFL) << 16)
                    | ((payload[3] & 0xFFL) << 24);
        }

        public boolean isOk() {
            return payload.length < 4 || errorCode() == 0L;
        }

        @Override
        public String toString() {
            return cmdName(cmd) + "/" + key + " seq=" + seq + " type=" + type + " len=" + payload.length
                    + (checksumsOk ? "" : " (плохая контрольная сумма)");
        }
    }

    public static String cmdName(int cmd) {
        switch (cmd) {
            case 0: return "NULL";
            case CMD_PING: return "PING";
            case CMD_INFO_SYNC: return "INFO_SYNC";
            case CMD_INFO_REPORT: return "INFO_REPORT";
            case CMD_SYSTEM_CTRL: return "SYSTEM_CTRL";
            case CMD_FLASH_OPT: return "FLASH_OPT";
            case CMD_AUTH: return "AUTH";
            case CMD_SYSTEM_CFG: return "SYSTEM_CFG";
            default: return "CMD_" + cmd;
        }
    }

    public static String resultName(long code) {
        switch ((int) code) {
            case 0: return "OK";
            case 1: return "ERROR";
            case 2: return "UNKNOWN";
            case 3: return "DATA_LENGTH_ERROR";
            case 4: return "DEVICE_KEY_EXIST";
            case 5: return "USER_PAIRED_TOO_MANY";
            default:
                if (code >= 100 && code <= 104) return "NFC_ERROR_" + code;
                if (code == 105 || code == 106) return "FILESYSTEM_ERROR_" + code;
                return "CODE_" + code;
        }
    }

    public static byte[] encode(int seq, int cmd, int key, byte[] payload) {
        if (payload == null)
            payload = new byte[0];
        byte[] out = new byte[HEADER_SIZE + payload.length];
        out[0] = 0x55;
        out[1] = (byte) 0xAA;
        out[2] = 0;                                  // version
        out[3] = (byte) TYPE_REQUEST;                // type 0, channel 0
        putU16(out, 4, seq & 0xFFFF);
        putU16(out, 6, cmd);
        putU16(out, 8, key);
        putU16(out, 10, payload.length);
        putU16(out, 12, sum16(payload, 0, payload.length));
        putU16(out, 14, sum16(out, 0, 14));
        System.arraycopy(payload, 0, out, HEADER_SIZE, payload.length);
        return out;
    }

    public static Frame decode(byte[] bytes) {
        if (bytes.length < HEADER_SIZE)
            throw new IllegalArgumentException("кадр короче заголовка");
        int length = u16(bytes, 10);
        if (bytes.length < HEADER_SIZE + length)
            throw new IllegalArgumentException("кадр короче своего payload");
        byte[] payload = Arrays.copyOfRange(bytes, HEADER_SIZE, HEADER_SIZE + length);
        boolean ok = u16(bytes, 14) == sum16(bytes, 0, 14) && u16(bytes, 12) == sum16(payload, 0, payload.length);
        return new Frame(u8(bytes, 3) & 0x0F, u8(bytes, 3) >>> 4, u16(bytes, 4), u16(bytes, 6), u16(bytes, 8),
                payload, ok);
    }

    public static int sum16(byte[] data, int from, int to) {
        int sum = 0;
        for (int i = from; i < to; i++)
            sum += data[i] & 0xFF;
        return sum & 0xFFFF;
    }

    public static int u8(byte[] data, int offset) {
        return data[offset] & 0xFF;
    }

    public static int u16(byte[] data, int offset) {
        return u8(data, offset) | (u8(data, offset + 1) << 8);
    }

    public static long u32(byte[] data, int offset) {
        return (u16(data, offset) & 0xFFFFL) | ((u16(data, offset + 2) & 0xFFFFL) << 16);
    }

    public static void putU16(byte[] data, int offset, int value) {
        data[offset] = (byte) value;
        data[offset + 1] = (byte) (value >>> 8);
    }

    /** VERIFY_DEVICE_KEY: AES-128-ECB(ключ = deviceKey, plaintext = challenge). */
    public static byte[] answerChallenge(byte[] deviceKey, byte[] challenge) {
        if (deviceKey.length != KEY_SIZE || challenge.length != KEY_SIZE)
            throw new IllegalArgumentException("ключ и challenge должны быть по 16 байт");
        try {
            Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(deviceKey, "AES"));
            return cipher.doFinal(challenge);
        } catch (Exception e) {
            throw new IllegalStateException("AES недоступен: " + e.getMessage(), e);
        }
    }

    /**
     * Ключ, который делает официальное приложение:
     * AES-128-ECB(key = пароль в UTF-8, дополненный нулями до 16 байт,
     *             plaintext = серийный номер в верхнем регистре, 17 символов, обрезанный до 16).
     * Полезно, если блок уже привязан к официальному приложению и пароль известен.
     */
    public static byte[] deriveVendorKey(String password, String serial) {
        byte[] pwd = new byte[KEY_SIZE];
        byte[] pwdBytes = password == null ? new byte[0] : password.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        System.arraycopy(pwdBytes, 0, pwd, 0, Math.min(pwdBytes.length, KEY_SIZE));

        byte[] serialBytes = (serial == null ? "" : serial.trim().toUpperCase())
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (serialBytes.length < KEY_SIZE)
            throw new IllegalArgumentException("серийный номер короче 16 символов");
        byte[] plain = Arrays.copyOf(serialBytes, KEY_SIZE);
        return answerChallenge(pwd, plain);
    }

    public static byte[] newDeviceKey() {
        byte[] key = new byte[KEY_SIZE];
        new SecureRandom().nextBytes(key);
        return key;
    }

    public static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data)
            sb.append(String.format("%02X", b));
        return sb.toString();
    }

    /** hex-строка в байты, null если не hex. Пробелы, двоеточия и дефисы игнорируются. */
    public static byte[] unhex(String text) {
        if (text == null)
            return null;
        String clean = text.replaceAll("[\\s:\\-]", "");
        if (clean.isEmpty() || clean.length() % 2 != 0 || !clean.matches("(?i)^[0-9a-f]+$"))
            return null;
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    /** Серийный номер из 6 байт: "A1:B2:C3:D4:E5:F6". */
    public static String serial(byte[] data, int offset) {
        StringBuilder sb = new StringBuilder();
        for (int i = offset; i < offset + 6 && i < data.length; i++) {
            if (sb.length() > 0)
                sb.append(':');
            sb.append(String.format("%02X", data[i]));
        }
        return sb.toString();
    }

    /** Ответ блока на AUTH (cmd 6 / key 0). */
    public static final class AuthInfo {
        public final int bindState;
        public final String serial;
        public final long number;
        public final long deviceType;
        public final long platform;
        public final String firmware;
        public final byte[] challenge;

        AuthInfo(int bindState, String serial, long number, long deviceType, long platform, String firmware,
                 byte[] challenge) {
            this.bindState = bindState;
            this.serial = serial;
            this.number = number;
            this.deviceType = deviceType;
            this.platform = platform;
            this.firmware = firmware;
            this.challenge = challenge;
        }

        public boolean isBound() {
            return bindState == 1;
        }

        public String deviceTypeName() {
            if (deviceType == 1) return "CAR_KEY";
            if (deviceType == 2) return "CAR_BOX";
            return "type " + deviceType;
        }

        public String platformName() {
            if (platform == 1) return "ATK";
            if (platform == 2) return "NORDIC";
            if (platform == 3) return "REALTEK";
            return "platform " + platform;
        }

        @Override
        public String toString() {
            return "bindState=" + bindState + " serial=" + serial + " " + deviceTypeName() + " "
                    + platformName() + " fw=" + firmware;
        }

        public static AuthInfo parse(byte[] payload) {
            if (payload.length < 41)
                throw new IllegalArgumentException("ответ AUTH " + payload.length + " байт, ожидалось минимум 41");
            return new AuthInfo(
                    u8(payload, 0),
                    serial(payload, 1),
                    u32(payload, 7),
                    u32(payload, 11),
                    u32(payload, 15),
                    u16(payload, 19) + "." + u16(payload, 21) + "." + u16(payload, 23),
                    Arrays.copyOfRange(payload, 25, 41));
        }
    }

    /** Сборка кадров из уведомлений: кадр готов, когда в буфере 16 + длина байт. */
    public static final class Assembler {
        private byte[] buffer = new byte[0];

        public List<Frame> push(byte[] chunk) {
            List<Frame> frames = new ArrayList<>();
            buffer = concat(buffer, chunk);
            while (true) {
                int start = findMagic();
                if (start < 0) {
                    int keep = buffer.length > 0 && buffer[buffer.length - 1] == (byte) 0xAA ? 1 : 0;
                    if (buffer.length > keep)
                        buffer = Arrays.copyOfRange(buffer, buffer.length - keep, buffer.length);
                    return frames;
                }
                if (start > 0)
                    buffer = Arrays.copyOfRange(buffer, start, buffer.length);
                if (buffer.length < HEADER_SIZE)
                    return frames;
                int total = HEADER_SIZE + u16(buffer, 10);
                if (buffer.length < total)
                    return frames;
                frames.add(decode(Arrays.copyOfRange(buffer, 0, total)));
                buffer = Arrays.copyOfRange(buffer, total, buffer.length);
            }
        }

        public void reset() {
            buffer = new byte[0];
        }

        private int findMagic() {
            for (int i = 0; i + 1 < buffer.length; i++) {
                byte a = buffer[i];
                byte b = buffer[i + 1];
                if ((a == (byte) 0xAA && b == 0x55) || (a == 0x55 && b == (byte) 0xAA))
                    return i;
            }
            return -1;
        }

        private static byte[] concat(byte[] a, byte[] b) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(a.length + b.length);
            out.write(a, 0, a.length);
            out.write(b, 0, b.length);
            return out.toByteArray();
        }
    }
}
