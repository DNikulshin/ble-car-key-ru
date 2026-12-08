package ru.dnikulshin.blecarkey;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.UUID;

/**
 * Профиль одного автомобиля: адрес BLE-модуля, UUID характеристики записи,
 * пакет авторизации и команды кнопок.
 *
 * Profile of one car: BLE module address, write characteristic UUID,
 * optional auth packet and command payloads.
 */
public class CarProfile {

    public static final String DEFAULT_SERVICE = "0000ffe0-0000-1000-8000-00805f9b34fb";
    public static final String DEFAULT_WRITE   = "0000ffe1-0000-1000-8000-00805f9b34fb";

    public String id;
    public String name;
    /** Тип протокола: "uart" (FFE0/FFE1, типовые hex-команды) или "ftk" (блоки redriverbear). */
    public String transport = FtkProtocol.TRANSPORT_UART;
    public String address;
    public String serviceUuid;
    public String writeUuid;
    public String notifyUuid;
    public String auth;
    public String cmdLock;
    public String cmdUnlock;
    public String cmdTrunk;
    public String cmdFind;
    /** Отключаться от модуля сразу после команды (рекомендуется: модуль держит одно соединение). */
    public boolean autoDisconnect = true;
    /** Использовать запись с подтверждением (WRITE) вместо WRITE_NO_RESPONSE. */
    public boolean writeResponse = false;
    /** Ключ FTK-блока (16 байт в hex); нужен только для протокола ftk. */
    public String deviceKey = "";

    public CarProfile() {
    }

    public static CarProfile createDefault(String address, String name) {
        CarProfile p = new CarProfile();
        p.id = UUID.randomUUID().toString();
        p.address = address == null ? "" : address.trim().toUpperCase();
        p.name = (name == null || name.trim().isEmpty())
                ? (p.address.isEmpty() ? "Мой автомобиль" : p.address)
                : name.trim();
        p.serviceUuid = DEFAULT_SERVICE;
        p.writeUuid = DEFAULT_WRITE;
        p.notifyUuid = "";
        p.auth = "";
        // Типовые пакеты китайских BLE-блоков ЦЗ. Замените на свои, снятые в терминале.
        p.cmdLock = "AA 01 01 55";
        p.cmdUnlock = "AA 01 02 55";
        p.cmdTrunk = "AA 01 03 55";
        p.cmdFind = "AA 01 04 55";
        p.autoDisconnect = true;
        p.writeResponse = false;
        return p;
    }

    public boolean isFtk() {
        return FtkProtocol.TRANSPORT_FTK.equals(transport);
    }

    /** 16-байтовый ключ блока или null. */
    public byte[] deviceKeyOrNull() {
        byte[] key = FtkProtocol.unhex(deviceKey);
        return key != null && key.length == FtkProtocol.KEY_SIZE ? key : null;
    }

    /** Профиль для FTK-блока (redriverbear/FTK): UUID фиксированы, команды заданы протоколом. */
    public static CarProfile createFtk(String address, String name) {
        CarProfile p = createDefault(address, name);
        p.transport = FtkProtocol.TRANSPORT_FTK;
        p.serviceUuid = FtkProtocol.SERVICE.toString();
        p.writeUuid = FtkProtocol.DATA.toString();
        p.notifyUuid = FtkProtocol.DATA.toString();
        p.writeResponse = false;
        p.cmdLock = "";
        p.cmdUnlock = "";
        p.cmdTrunk = "";
        p.cmdFind = "";
        return p;
    }

    public boolean hasAddress() {
        return address != null && !address.trim().isEmpty();
    }

    public UUID serviceUuidOrNull() {
        return parseUuid(serviceUuid);
    }

    public UUID writeUuidOrNull() {
        return parseUuid(writeUuid);
    }

    public UUID notifyUuidOrNull() {
        return parseUuid(notifyUuid);
    }

    static UUID parseUuid(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        // Короткая форма 0xFFE1 / FFE1 / 180F
        if (t.matches("(?i)^(0x)?[0-9a-f]{4}$")) {
            String shortUuid = t.replaceFirst("(?i)^0x", "").toLowerCase();
            return UUID.fromString("0000" + shortUuid + "-0000-1000-8000-00805f9b34fb");
        }
        try {
            return UUID.fromString(t);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public CarProfile copy() {
        CarProfile p = new CarProfile();
        p.id = id;
        p.name = name;
        p.address = address;
        p.serviceUuid = serviceUuid;
        p.writeUuid = writeUuid;
        p.notifyUuid = notifyUuid;
        p.auth = auth;
        p.cmdLock = cmdLock;
        p.cmdUnlock = cmdUnlock;
        p.cmdTrunk = cmdTrunk;
        p.cmdFind = cmdFind;
        p.autoDisconnect = autoDisconnect;
        p.writeResponse = writeResponse;
        p.transport = transport;
        p.deviceKey = deviceKey;
        return p;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", safe(id));
        o.put("name", safe(name));
        o.put("address", safe(address));
        o.put("service", safe(serviceUuid));
        o.put("write", safe(writeUuid));
        o.put("notify", safe(notifyUuid));
        o.put("auth", safe(auth));
        o.put("lock", safe(cmdLock));
        o.put("unlock", safe(cmdUnlock));
        o.put("trunk", safe(cmdTrunk));
        o.put("find", safe(cmdFind));
        o.put("autoDisconnect", autoDisconnect);
        o.put("writeResponse", writeResponse);
        o.put("transport", safe(transport));
        o.put("deviceKey", safe(deviceKey));
        return o;
    }

    public static CarProfile fromJson(JSONObject o) throws JSONException {
        CarProfile p = new CarProfile();
        p.id = o.optString("id", UUID.randomUUID().toString());
        p.name = o.optString("name", "Автомобиль");
        p.address = o.optString("address", "");
        p.serviceUuid = o.optString("service", DEFAULT_SERVICE);
        p.writeUuid = o.optString("write", DEFAULT_WRITE);
        p.notifyUuid = o.optString("notify", "");
        p.auth = o.optString("auth", "");
        p.cmdLock = o.optString("lock", "");
        p.cmdUnlock = o.optString("unlock", "");
        p.cmdTrunk = o.optString("trunk", "");
        p.cmdFind = o.optString("find", "");
        p.autoDisconnect = o.optBoolean("autoDisconnect", true);
        p.writeResponse = o.optBoolean("writeResponse", false);
        p.transport = o.optString("transport", FtkProtocol.TRANSPORT_UART);
        p.deviceKey = o.optString("deviceKey", "");
        return p;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
