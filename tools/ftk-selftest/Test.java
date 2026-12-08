import ru.dnikulshin.blecarkey.FtkProtocol;

public class Test {
    static int fails = 0;
    static void check(String name, Object got, Object want) {
        boolean ok = String.valueOf(got).equals(String.valueOf(want));
        if (!ok) fails++;
        System.out.println((ok ? "OK   " : "FAIL ") + name + "  got=" + got + (ok ? "" : "  want=" + want));
    }
    public static void main(String[] args) {
        // примеры из PROTOCOL.md
        check("AUTH seq=0", FtkProtocol.hex(FtkProtocol.encode(0, 6, 0, new byte[0])),
                "55AA00000000060000000000000501");
        check("QUICK UNLOCK seq=1", FtkProtocol.hex(FtkProtocol.encode(1, 4, 100, new byte[0])),
                "55AA0000010004006400000000006801");

        // разбор кадра блок -> телефон (magic AA 55), ответ AUTH
        byte[] payload = new byte[45];
        payload[0] = 1; // bindState = 1
        byte[] serial = {0x41,0x42,0x43,0x44,0x45,0x46};
        System.arraycopy(serial, 0, payload, 1, 6);
        for (int i = 0; i < 16; i++) payload[25 + i] = (byte) (i + 1);
        byte[] frame = new byte[16 + payload.length];
        frame[0] = (byte) 0xAA; frame[1] = 0x55;
        frame[3] = 1;
        FtkProtocol.putU16(frame, 4, 0);
        FtkProtocol.putU16(frame, 6, 6);
        FtkProtocol.putU16(frame, 8, 0);
        FtkProtocol.putU16(frame, 10, payload.length);
        FtkProtocol.putU16(frame, 12, FtkProtocol.sum16(payload, 0, payload.length));
        FtkProtocol.putU16(frame, 14, FtkProtocol.sum16(frame, 0, 14));
        System.arraycopy(payload, 0, frame, 16, payload.length);

        FtkProtocol.Frame decoded = FtkProtocol.decode(frame);
        check("decode cmd", decoded.cmd, 6);
        check("decode checksums", decoded.checksumsOk, true);
        FtkProtocol.AuthInfo info = FtkProtocol.AuthInfo.parse(decoded.payload);
        check("bindState", info.bindState, 1);
        check("serial", info.serial, "41:42:43:44:45:46");
        check("challenge", FtkProtocol.hex(info.challenge), "0102030405060708090A0B0C0D0E0F10");

        // AES-128-ECB/NoPadding, ключ нули, plaintext нули -> известный вектор
        byte[] zeros = new byte[16];
        check("AES(zero,zero)", FtkProtocol.hex(FtkProtocol.answerChallenge(zeros, zeros)),
                "66E94BD4EF8A2C3B884CFA59CA342B2E");

        // сборка кадра из двух половин
        FtkProtocol.Assembler asm = new FtkProtocol.Assembler();
        byte[] part1 = java.util.Arrays.copyOfRange(frame, 0, 10);
        byte[] part2 = java.util.Arrays.copyOfRange(frame, 10, frame.length);
        check("assembler half1", asm.push(part1).size(), 0);
        check("assembler half2", asm.push(part2).size(), 1);

        // мусор перед кадром не должен ломать поток
        FtkProtocol.Assembler asm2 = new FtkProtocol.Assembler();
        byte[] noisy = new byte[frame.length + 3];
        noisy[0] = 0x11; noisy[1] = 0x22; noisy[2] = 0x33;
        System.arraycopy(frame, 0, noisy, 3, frame.length);
        check("assembler with noise", asm2.push(noisy).size(), 1);

        // ключ официального приложения: AES(пароль, серийник)
        byte[] vendorKey = FtkProtocol.deriveVendorKey("1234", "41:42:43:44:45:46");
        check("vendor key length", vendorKey.length, 16);
        System.out.println("vendor key 1234/41:42:43:44:45:46 = " + FtkProtocol.hex(vendorKey));

        System.out.println(fails == 0 ? "\nВСЕ ПРОВЕРКИ ПРОЙДЕНЫ" : "\nПРОВАЛОВ: " + fails);
        System.exit(fails == 0 ? 0 : 1);
    }
}
