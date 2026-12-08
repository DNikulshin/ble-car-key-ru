package ru.dnikulshin.blecarkey;

import android.os.Handler;

import java.util.HashMap;
import java.util.Map;

/**
 * Сессия с FTK-блоком поверх BLE-соединения: запрос/ответ с sequence id,
 * сопряжение по AES-128 и команды автомобиля.
 *
 * Логика повторяет BtCarKey (GPL-3.0, Simone Luconi): AUTH → (SET_DEVICE_KEY для нового блока
 * или VERIFY_DEVICE_KEY для привязанного) → команды SYSTEM_CTRL.
 */
class FtkSession {

    interface Sender {
        void send(byte[] frame) throws Exception;
    }

    interface Listener {
        void onLog(String line);

        /** Сопряжение/проверка ключа прошли — можно отправлять команды. */
        void onReady(String info);

        void onCommandSent(String label);

        void onError(String message);
    }

    private static final long TIMEOUT_MS = 10000L;

    private interface Answer {
        void onFrame(FtkProtocol.Frame frame);
    }

    private static final class Pending {
        final int cmd;
        final Answer answer;
        Runnable timeout;

        Pending(int cmd, Answer answer) {
            this.cmd = cmd;
            this.answer = answer;
        }
    }

    private final Handler handler;
    private final Sender sender;
    private final ProfileStore store;
    private final CarProfile profile;
    private final Listener listener;
    private final FtkProtocol.Assembler assembler = new FtkProtocol.Assembler();
    private final Map<Integer, Pending> pending = new HashMap<>();

    private int nextSeq;
    private boolean closed;
    private Runnable onReady;

    FtkSession(Handler handler, Sender sender, ProfileStore store, CarProfile profile, Listener listener) {
        this.handler = handler;
        this.sender = sender;
        this.store = store;
        this.profile = profile;
        this.listener = listener;
    }

    /**
     * Начинает сопряжение/проверку. После успеха вызывает onReady и уже оттуда можно
     * отправлять команду.
     */
    void authenticate(Runnable onReady) {
        this.onReady = onReady;
        request(FtkProtocol.CMD_AUTH, FtkProtocol.AUTH_HELLO, new byte[0], frame -> {
            FtkProtocol.AuthInfo info;
            try {
                info = FtkProtocol.AuthInfo.parse(frame.payload);
            } catch (Exception e) {
                fail("Ответ блока не разобран: " + e.getMessage());
                return;
            }
            listener.onLog("Блок: " + info);
            if (!info.isBound()) {
                pairNewKey();
                return;
            }
            byte[] key = profile.deviceKeyOrNull();
            if (key == null) {
                fail("Блок привязан к другому приложению. Отвяжите его в официальном приложении "
                        + "или укажите ключ блока в настройках авто.");
                return;
            }
            listener.onLog("Проверка ключа блока");
            request(FtkProtocol.CMD_AUTH, FtkProtocol.AUTH_VERIFY_KEY,
                    FtkProtocol.answerChallenge(key, info.challenge), verifyAnswer -> {
                        if (!verifyAnswer.isOk()) {
                            fail("Ключ не подошёл (" + FtkProtocol.resultName(verifyAnswer.errorCode()) + ")");
                            return;
                        }
                        ready("Ключ подтверждён");
                    });
        });
    }

    /** Новый блок: генерируем ключ, сохраняем его до отправки и привязываем блок. */
    private void pairNewKey() {
        final byte[] key = FtkProtocol.newDeviceKey();
        profile.deviceKey = FtkProtocol.hex(key);
        store.save(profile);
        listener.onLog("Блок без ключа — привязываем этот телефон");
        request(FtkProtocol.CMD_AUTH, FtkProtocol.AUTH_SET_KEY, key, frame -> {
            if (!frame.isOk()) {
                profile.deviceKey = "";
                store.save(profile);
                fail("Блок отказал в привязке (" + FtkProtocol.resultName(frame.errorCode()) + ")");
                return;
            }
            ready("Блок привязан к этому телефону");
        });
    }

    private void ready(String info) {
        listener.onReady(info);
        Runnable action = onReady;
        onReady = null;
        if (action != null)
            action.run();
    }

    /** Команда автомобиля: 100 открыть, 101 закрыть, 115 багажник, 106 автозапуск. */
    void sendCarCommand(final int ctrlKey, final String label) {
        request(FtkProtocol.CMD_SYSTEM_CTRL, ctrlKey, new byte[0], frame -> {
            if (frame.isOk()) {
                listener.onCommandSent(label);
            } else {
                listener.onError("Блок отклонил «" + label + "» (" + FtkProtocol.resultName(frame.errorCode()) + ")");
            }
        });
    }

    /** Уведомление от блока. */
    void onData(byte[] chunk) {
        if (closed)
            return;
        for (FtkProtocol.Frame frame : assembler.push(chunk))
            dispatch(frame);
    }

    void close() {
        closed = true;
        synchronized (pending) {
            for (Pending p : pending.values())
                if (p.timeout != null)
                    handler.removeCallbacks(p.timeout);
            pending.clear();
        }
        assembler.reset();
    }

    private void dispatch(FtkProtocol.Frame frame) {
        if (!frame.checksumsOk)
            listener.onLog("Кадр с плохой контрольной суммой: " + frame);
        Pending waiting;
        synchronized (pending) {
            waiting = pending.get(frame.seq);
            if (waiting != null && waiting.cmd == frame.cmd && frame.type != FtkProtocol.TYPE_REPORT)
                pending.remove(frame.seq);
            else
                waiting = null;
        }
        if (waiting == null) {
            listener.onLog("← " + frame);
            return;
        }
        if (waiting.timeout != null)
            handler.removeCallbacks(waiting.timeout);
        listener.onLog("← " + frame);
        waiting.answer.onFrame(frame);
    }

    private void request(final int cmd, final int key, byte[] payload, final Answer answer) {
        if (closed)
            return;
        final int seq = nextSeq;
        nextSeq = (nextSeq + 1) & 0xFFFF;
        final Pending p = new Pending(cmd, answer);
        synchronized (pending) {
            pending.put(seq, p);
        }
        p.timeout = () -> {
            synchronized (pending) {
                pending.remove(seq);
            }
            // Команда SYSTEM_CTRL без ответа часто всё равно выполняется — не считаем это ошибкой связи
            if (cmd == FtkProtocol.CMD_SYSTEM_CTRL)
                listener.onCommandSent("команда отправлена, блок не ответил");
            else
                fail("Нет ответа: " + FtkProtocol.cmdName(cmd) + "/" + key);
        };
        handler.postDelayed(p.timeout, TIMEOUT_MS);
        byte[] frame = FtkProtocol.encode(seq, cmd, key, payload);
        listener.onLog("→ " + FtkProtocol.cmdName(cmd) + "/" + key + " seq=" + seq
                + (payload.length > 0 ? " (" + payload.length + " байт)" : ""));
        try {
            sender.send(frame);
        } catch (Exception e) {
            synchronized (pending) {
                pending.remove(seq);
            }
            handler.removeCallbacks(p.timeout);
            fail("Не удалось отправить: " + e.getMessage());
        }
    }

    private void fail(String message) {
        listener.onError(message);
    }
}
