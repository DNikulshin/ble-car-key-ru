package ru.dnikulshin.blecarkey;

import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Хранилище профилей автомобилей в SharedPreferences.
 * Профиль можно выгрузить в компактный текстовый ключ и перенести на другое устройство.
 *
 * Car profiles in SharedPreferences, with a compact text key for sharing between phones.
 */
public class ProfileStore {

    public static final String KEY_PREFIX = "BLCK1:";

    private static final String PREFS = "car_profiles";
    private static final String KEY_LIST = "profiles";
    private static final String KEY_SELECTED = "selected";

    private final SharedPreferences prefs;

    public ProfileStore(android.content.Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE);
    }

    public List<CarProfile> all() {
        ArrayList<CarProfile> result = new ArrayList<>();
        String raw = prefs.getString(KEY_LIST, "[]");
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                try {
                    result.add(CarProfile.fromJson(array.getJSONObject(i)));
                } catch (JSONException ignored) {
                }
            }
        } catch (JSONException ignored) {
        }
        return result;
    }

    public CarProfile find(String id) {
        for (CarProfile p : all())
            if (p.id != null && p.id.equals(id))
                return p;
        return null;
    }

    public CarProfile selected() {
        List<CarProfile> list = all();
        if (list.isEmpty())
            return null;
        String selectedId = prefs.getString(KEY_SELECTED, "");
        for (CarProfile p : list)
            if (p.id != null && p.id.equals(selectedId))
                return p;
        return list.get(0);
    }

    public void select(String id) {
        prefs.edit().putString(KEY_SELECTED, id == null ? "" : id).apply();
    }

    public void save(CarProfile profile) {
        if (profile == null || profile.id == null)
            return;
        List<CarProfile> list = all();
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (profile.id.equals(list.get(i).id)) {
                list.set(i, profile);
                replaced = true;
                break;
            }
        }
        if (!replaced)
            list.add(profile);
        writeList(list);
        if (prefs.getString(KEY_SELECTED, "").isEmpty())
            select(profile.id);
    }

    public void delete(String id) {
        List<CarProfile> list = all();
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id != null && list.get(i).id.equals(id)) {
                list.remove(i);
                break;
            }
        }
        writeList(list);
        if (id != null && id.equals(prefs.getString(KEY_SELECTED, ""))) {
            prefs.edit().putString(KEY_SELECTED, list.isEmpty() ? "" : list.get(0).id).apply();
        }
    }

    private void writeList(List<CarProfile> list) {
        JSONArray array = new JSONArray();
        for (CarProfile p : list) {
            try {
                array.put(p.toJson());
            } catch (JSONException ignored) {
            }
        }
        prefs.edit().putString(KEY_LIST, array.toString()).apply();
    }

    /**
     * Ключ доступа: "BLCK1:" + base64url(JSON профиля). Переносится любым мессенджером.
     */
    public String exportKey(CarProfile profile) {
        try {
            byte[] json = profile.toJson().toString().getBytes(StandardCharsets.UTF_8);
            String body = Base64.encodeToString(json, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            return KEY_PREFIX + body;
        } catch (JSONException e) {
            return "";
        }
    }

    /**
     * Разбирает ключ из произвольного текста (сообщение вместе с пояснением).
     *
     * @throws IllegalArgumentException если строка не содержит валидный ключ
     */
    public CarProfile parseKey(String text) {
        if (text == null)
            throw new IllegalArgumentException("Пустой ключ");
        int pos = text.indexOf(KEY_PREFIX);
        if (pos < 0)
            throw new IllegalArgumentException("В тексте нет ключа " + KEY_PREFIX);
        String rest = text.substring(pos + KEY_PREFIX.length()).trim();
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '=') {
                body.append(c);
            } else {
                break;
            }
        }
        if (body.length() == 0)
            throw new IllegalArgumentException("Ключ пустой");
        try {
            byte[] json;
            try {
                json = Base64.decode(body.toString(), Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            } catch (IllegalArgumentException e) {
                json = Base64.decode(body.toString(), Base64.DEFAULT);
            }
            CarProfile p = CarProfile.fromJson(new JSONObject(new String(json, StandardCharsets.UTF_8)));
            if (!p.hasAddress())
                throw new IllegalArgumentException("В ключе нет MAC-адреса модуля");
            if (p.name == null || p.name.trim().isEmpty())
                p.name = p.address;
            return p;
        } catch (JSONException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Ключ повреждён: " + e.getMessage());
        }
    }
}
