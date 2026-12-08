package ru.dnikulshin.blecarkey;

import android.Manifest;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.InputType;
import android.text.method.ScrollingMovementMethod;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import java.util.List;

/**
 * Главный экран: выбранный автомобиль, кнопки команд, ключ доступа, журнал.
 *
 * One command = connect → (auth) → command → disconnect. The BLE module of a
 * central lock accepts a single connection, so the socket is closed by default.
 */
public class GarageFragment extends Fragment implements ServiceConnection, SerialListener {

    /**
     * Кандидаты для подбора команд: пары {подпись, полезная нагрузка}.
     * Наборы взяты из типовых протоколов китайских BLE-блоков ЦЗ (см. docs/README).
     */
    private static final String[][] PROBE_CANDIDATES = {
            {"AA 01 01 55", "AA 01 01 55"},
            {"AA 01 02 55", "AA 01 02 55"},
            {"AA 01 03 55", "AA 01 03 55"},
            {"AA 01 04 55", "AA 01 04 55"},
            {"FF 01 01 01", "FF 01 01 01"},
            {"FF 01 02 02", "FF 01 02 02"},
            {"FF 01 03 03", "FF 01 03 03"},
            {"A1 01 00 00", "A1 01 00 00"},
            {"A1 02 00 00", "A1 02 00 00"},
            {"A1 03 00 00", "A1 03 00 00"},
            {"01 (hex)", "01"},
            {"02 (hex)", "02"},
            {"03 (hex)", "03"},
            {"«1» текстом", "1"},
            {"«2» текстом", "2"},
            {"«3» текстом", "3"},
            {"OPEN", "OPEN"},
            {"CLOSE", "CLOSE"},
            {"TRUNK", "TRUNK"},
            {"AA 55 01 00 00 00", "AA 55 01 00 00 00"},
    };
    private static final int PROBE_PAUSE_MS = 4000;

    private static final int CONNECT_TIMEOUT_MS = 12000;
    private static final int COMMAND_HOLD_MS = 900;
    private static final int AUTH_HOLD_MS = 300;
    private static final int LOG_MAX_LINES = 120;

    private enum State {IDLE, CONNECTING, READY}

    private ProfileStore store;
    private SerialService service;
    private SerialSocket socket;
    private boolean bound;
    private boolean ownsConnection;
    private String connectedAddress;
    private State state = State.IDLE;

    private String pendingLabel;
    private byte[] pendingCommand;
    /** Подкоманда FTK (SYSTEM_CTRL), ожидающая подключения; -1 — нет. */
    private int pendingFtkCtrl = -1;
    private FtkSession ftkSession;
    private boolean ftkAuthenticated;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable timeoutRunnable;
    private Runnable disconnectRunnable;
    private Runnable pendingServiceAction;
    private Runnable afterPermission;
    private Runnable probeRunnable;
    private int probeIndex;

    private TextView tvCarName, tvCarAddress, tvConnection, tvLog;
    private ActivityResultLauncher<String[]> permissionLauncher;

    private final StringBuilder logBuilder = new StringBuilder();

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setHasOptionsMenu(true);
        store = new ProfileStore(requireContext());
        permissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestMultiplePermissions(),
                granted -> {
                    boolean allGranted = true;
                    for (Boolean value : granted.values())
                        allGranted &= value != null && value;
                    Runnable action = afterPermission;
                    afterPermission = null;
                    if (allGranted && action != null)
                        action.run();
                    else
                        toast(getString(R.string.bluetooth_permission_denied, getString(R.string.app_name)));
                });
    }

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.fragment_garage, container, false);
        tvCarName = view.findViewById(R.id.tv_car_name);
        tvCarAddress = view.findViewById(R.id.tv_car_address);
        tvConnection = view.findViewById(R.id.tv_connection);
        tvLog = view.findViewById(R.id.tv_log);
        tvLog.setMovementMethod(new ScrollingMovementMethod());

        view.findViewById(R.id.btn_unlock).setOnClickListener(v -> onCommandButton(getString(R.string.btn_unlock), Command.UNLOCK));
        view.findViewById(R.id.btn_lock).setOnClickListener(v -> onCommandButton(getString(R.string.btn_lock), Command.LOCK));
        view.findViewById(R.id.btn_trunk).setOnClickListener(v -> onCommandButton(getString(R.string.btn_trunk), Command.TRUNK));
        btnFind = view.findViewById(R.id.btn_find);
        btnFind.setOnClickListener(v -> onCommandButton(btnFind.getText().toString(), Command.FIND));

        view.findViewById(R.id.btn_choose_car).setOnClickListener(v -> chooseCar());
        view.findViewById(R.id.btn_add_car).setOnClickListener(v -> addCar());
        view.findViewById(R.id.btn_keys).setOnClickListener(v -> showKeyDialog());
        view.findViewById(R.id.btn_terminal).setOnClickListener(v -> openTerminal());
        view.findViewById(R.id.btn_edit_car).setOnClickListener(v -> {
            CarProfile p = store.selected();
            if (p == null) {
                toast(getString(R.string.no_car_for_key));
                addCar();
            } else {
                editCar(p);
            }
        });
        view.findViewById(R.id.tv_car_name).setOnClickListener(v -> chooseCar());
        return view;
    }

    private enum Command {LOCK, UNLOCK, TRUNK, FIND}

    private TextView btnFind;

    /** Кнопка команды: для FTK-блока подкоманда задана протоколом, для UART — из профиля. */
    private void onCommandButton(String label, Command command) {
        CarProfile profile = store.selected();
        if (profile == null) {
            toast(getString(R.string.no_car_for_key));
            addCar();
            return;
        }
        if (!profile.hasAddress()) {
            toast(getString(R.string.error_address_invalid));
            editCar(profile);
            return;
        }
        if (profile.isFtk()) {
            final int ctrlKey;
            switch (command) {
                case UNLOCK: ctrlKey = FtkProtocol.CTRL_UNLOCK; break;
                case LOCK: ctrlKey = FtkProtocol.CTRL_LOCK; break;
                case TRUNK: ctrlKey = FtkProtocol.CTRL_TRUNK; break;
                default: ctrlKey = FtkProtocol.CTRL_REMOTE_START; break;
            }
            withBluetoothPermission(() -> sendFtkCommand(profile, label, ctrlKey));
            return;
        }
        runCommand(label, cmdOf(command));
    }

    private void sendFtkCommand(CarProfile profile, String label, int ctrlKey) {
        if (state == State.READY && ftkAuthenticated && ftkSession != null
                && connectedAddress != null && connectedAddress.equals(profile.address)) {
            ftkSession.sendCarCommand(ctrlKey, label);
            return;
        }
        pendingLabel = label;
        pendingFtkCtrl = ctrlKey;
        withService(() -> connect(profile));
    }

    private String cmdOf(Command command) {
        CarProfile p = store.selected();
        if (p == null)
            return null;
        switch (command) {
            case LOCK:
                return p.cmdLock;
            case UNLOCK:
                return p.cmdUnlock;
            case TRUNK:
                return p.cmdTrunk;
            default:
                return p.cmdFind;
        }
    }

    /*
     * Lifecycle
     */
    @Override
    public void onStart() {
        super.onStart();
        if (service != null)
            service.attach(this);
        refreshUi();
    }

    @Override
    public void onStop() {
        stopProbeWalk();
        if (service != null && !requireActivity().isChangingConfigurations())
            service.detach();
        if (ownsConnection)
            disconnect(null);
        super.onStop();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onAttach(@NonNull android.app.Activity activity) {
        super.onAttach(activity);
        Context context = activity.getApplicationContext();
        activity.bindService(new Intent(context, SerialService.class), this, Context.BIND_AUTO_CREATE);
        bound = true;
    }

    @Override
    public void onDetach() {
        cancelTimers();
        if (bound) {
            try {
                requireActivity().unbindService(this);
            } catch (Exception ignored) {
            }
            bound = false;
        }
        super.onDetach();
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder binder) {
        service = ((SerialService.SerialBinder) binder).getService();
        if (isAdded())
            service.attach(this);
        if (pendingServiceAction != null) {
            Runnable action = pendingServiceAction;
            pendingServiceAction = null;
            action.run();
        }
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        service = null;
    }

    /*
     * Меню
     */
    @Override
    public void onCreateOptionsMenu(@NonNull Menu menu, @NonNull MenuInflater inflater) {
        inflater.inflate(R.menu.menu_garage, menu);
        MenuItem probe = menu.findItem(R.id.menu_probe);
        CarProfile current = store.selected();
        if (probe != null)
            probe.setVisible(current == null || !current.isFtk());
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.menu_add_car) {
            addCar();
            return true;
        } else if (id == R.id.menu_edit_car) {
            CarProfile p = store.selected();
            if (p == null) {
                addCar();
            } else {
                editCar(p);
            }
            return true;
        } else if (id == R.id.menu_share_key) {
            showKeyDialog();
            return true;
        } else if (id == R.id.menu_import_key) {
            importKeyDialog("");
            return true;
        } else if (id == R.id.menu_probe) {
            showProbeDialog();
            return true;
        } else if (id == R.id.menu_terminal) {
            openTerminal();
            return true;
        } else if (id == R.id.menu_about) {
            showAbout();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    /*
     * Команды
     */
    private void runCommand(String label, String rawCommand) {
        CarProfile p = store.selected();
        if (p == null) {
            toast(getString(R.string.no_car_for_key));
            addCar();
            return;
        }
        final byte[] command = CommandCodec.encode(rawCommand);
        if (command == null) {
            toast("Команда «" + label + "» не задана");
            editCar(p);
            return;
        }
        if (!p.hasAddress()) {
            toast(getString(R.string.error_address_invalid));
            editCar(p);
            return;
        }
        withBluetoothPermission(() -> sendCommand(p, label, command));
    }

    private void sendCommand(CarProfile profile, String label, byte[] command) {
        if (state == State.READY && service != null && socket != null
                && connectedAddress != null && connectedAddress.equals(profile.address)) {
            try {
                service.write(command);
                log("→ " + label + ": " + TextUtil.toHexString(command));
                status("Отправлено: " + label);
                if (profile.autoDisconnect)
                    scheduleDisconnect();
            } catch (Exception e) {
                fail(e);
            }
            return;
        }
        pendingLabel = label;
        pendingCommand = command;
        withService(() -> connect(profile));
    }

    private void connect(CarProfile profile) {
        if (service == null) {
            toast("Сервис Bluetooth ещё не готов, повторите");
            return;
        }
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            toast(getString(R.string.devices_bluetooth_off));
            return;
        }
        if (state != State.IDLE)
            disconnect(null);
        try {
            BluetoothDevice device = adapter.getRemoteDevice(profile.address);
            socket = new SerialSocket(requireContext().getApplicationContext(), device,
                    profile.serviceUuidOrNull(), profile.writeUuidOrNull(),
                    profile.notifyUuidOrNull(), profile.writeResponse,
                    profile.isFtk() ? FtkProtocol.MTU : 0);
            connectedAddress = profile.address;
            ownsConnection = true;
            state = State.CONNECTING;
            status(getString(R.string.state_connecting) + ": " + profile.name);
            service.connect(socket);
            scheduleTimeout();
        } catch (Exception e) {
            fail(e);
        }
    }

    private void scheduleTimeout() {
        cancelTimeout();
        timeoutRunnable = () -> {
            if (state == State.CONNECTING) {
                status("Таймаут подключения");
                log("Модуль не ответил за " + CONNECT_TIMEOUT_MS / 1000 + " с. Проверьте питание блока и что к нему не подключён другой телефон.");
                disconnect(null);
            }
        };
        handler.postDelayed(timeoutRunnable, CONNECT_TIMEOUT_MS);
    }

    private void cancelTimeout() {
        if (timeoutRunnable != null) {
            handler.removeCallbacks(timeoutRunnable);
            timeoutRunnable = null;
        }
    }

    private void scheduleDisconnect() {
        if (disconnectRunnable != null)
            handler.removeCallbacks(disconnectRunnable);
        disconnectRunnable = () -> {
            disconnectRunnable = null;
            disconnect(null);
        };
        handler.postDelayed(disconnectRunnable, COMMAND_HOLD_MS);
    }

    private void disconnect(String note) {
        cancelTimers();
        boolean wasActive = state != State.IDLE;
        state = State.IDLE;
        ownsConnection = false;
        pendingCommand = null;
        pendingLabel = null;
        pendingFtkCtrl = -1;
        ftkAuthenticated = false;
        if (ftkSession != null) {
            ftkSession.close();
            ftkSession = null;
        }
        if (service != null && wasActive) {
            try {
                service.disconnect();
            } catch (Exception ignored) {
            }
        }
        socket = null;
        connectedAddress = null;
        refreshUi();
        if (note != null)
            status(note);
    }

    private void cancelTimers() {
        cancelTimeout();
        if (disconnectRunnable != null) {
            handler.removeCallbacks(disconnectRunnable);
            disconnectRunnable = null;
        }
    }

    private void withService(Runnable action) {
        if (service != null) {
            action.run();
        } else {
            pendingServiceAction = action;
        }
    }

    private void withBluetoothPermission(Runnable action) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            action.run();
            return;
        }
        Context context = requireContext();
        boolean granted = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                && context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
        if (granted) {
            action.run();
            return;
        }
        afterPermission = action;
        permissionLauncher.launch(new String[]{
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
        });
    }

    /*
     * SerialListener
     */
    @Override
    public void onSerialConnect() {
        if (!isAdded())
            return;
        state = State.READY;
        cancelTimeout();
        CarProfile profile = store.selected();
        if (profile != null && profile.isFtk()) {
            startFtkSession(profile);
            refreshUi();
            return;
        }
        String summary = socket != null ? socket.getConnectionSummary() : "";
        log("Подключено. " + summary);
        if (profile != null && CommandCodec.encode(profile.auth) != null && service != null) {
            byte[] auth = CommandCodec.encode(profile.auth);
            try {
                service.write(auth);
                log("→ авторизация: " + TextUtil.toHexString(auth));
            } catch (Exception e) {
                fail(e);
                return;
            }
            handler.postDelayed(this::sendPending, AUTH_HOLD_MS);
        } else {
            sendPending();
        }
        refreshUi();
    }

    private void startFtkSession(final CarProfile profile) {
        ftkAuthenticated = false;
        ftkSession = new FtkSession(handler, frame -> {
            if (service == null)
                throw new IllegalStateException("нет соединения");
            service.write(frame);
        }, store, profile, new FtkSession.Listener() {
            @Override
            public void onLog(String line) {
                log(line);
            }

            @Override
            public void onReady(String info) {
                ftkAuthenticated = true;
                status(info);
                sendPending();
            }

            @Override
            public void onCommandSent(String label) {
                status("Отправлено: " + label);
                CarProfile current = store.selected();
                if (current == null || current.autoDisconnect)
                    scheduleDisconnect();
            }

            @Override
            public void onError(String message) {
                status(message);
                log("Ошибка FTK: " + message);
                toast(message);
                disconnect(null);
            }
        });
        ftkSession.authenticate(null);
    }

    private void sendPending() {
        if (pendingFtkCtrl >= 0) {
            int ctrl = pendingFtkCtrl;
            String label = pendingLabel;
            pendingFtkCtrl = -1;
            pendingLabel = null;
            if (ftkSession != null && ftkAuthenticated)
                ftkSession.sendCarCommand(ctrl, label == null ? "команда" : label);
            return;
        }
        if (pendingCommand == null || service == null)
            return;
        byte[] command = pendingCommand;
        String label = pendingLabel;
        pendingCommand = null;
        pendingLabel = null;
        try {
            service.write(command);
            log("→ " + label + ": " + TextUtil.toHexString(command));
            status("Отправлено: " + label);
            CarProfile profile = store.selected();
            if (profile == null || profile.autoDisconnect)
                scheduleDisconnect();
        } catch (Exception e) {
            fail(e);
        }
    }

    @Override
    public void onSerialConnectError(Exception e) {
        if (!isAdded())
            return;
        log("Ошибка подключения: " + e.getMessage());
        fail(e);
    }

    @Override
    public void onSerialIoError(Exception e) {
        if (!isAdded())
            return;
        log("Соединение потеряно: " + e.getMessage());
        fail(e);
    }

    @Override
    public void onSerialRead(byte[] data) {
        if (!isAdded())
            return;
        if (ftkSession != null) {
            ftkSession.onData(data);
            return;
        }
        log("← " + TextUtil.toHexString(data));
    }

    @Override
    public void onSerialRead(java.util.ArrayDeque<byte[]> datas) {
        for (byte[] data : datas)
            onSerialRead(data);
    }

    private void fail(Exception e) {
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        toast(message);
        disconnect(null);
        status("Ошибка: " + message);
    }

    /*
     * UI
     */
    private void refreshUi() {
        if (!isAdded())
            return;
        CarProfile p = store.selected();
        if (p == null) {
            tvCarName.setText(R.string.car_none);
            tvCarAddress.setText(R.string.car_none_hint);
        } else {
            tvCarName.setText(p.name);
            tvCarAddress.setText(p.address + "  ·  "
                    + (p.isFtk() ? getString(R.string.transport_ftk_short) : shortUuid(p.writeUuid)));
        }
        if (btnFind != null)
            btnFind.setText(store.selected() != null && store.selected().isFtk()
                    ? R.string.btn_remote_start : R.string.btn_find);
        if (getActivity() != null)
            getActivity().invalidateOptionsMenu();
        if (state == State.READY)
            tvConnection.setText(R.string.state_connected);
        else if (state == State.CONNECTING)
            tvConnection.setText(R.string.state_connecting);
        else
            tvConnection.setText(R.string.state_disconnected);
    }

    private static String shortUuid(String uuid) {
        if (uuid == null || uuid.trim().isEmpty())
            return "UUID по автоопределению";
        String t = uuid.trim().toLowerCase();
        if (t.matches("^(0x)?[0-9a-f]{4}$"))
            return "0x" + t.replaceFirst("^0x", "").toUpperCase();
        if (t.matches("^0000[0-9a-f]{4}-0000-1000-8000-00805f9b34fb$"))
            return "0x" + t.substring(4, 8).toUpperCase();
        return t;
    }

    private void status(String text) {
        if (isAdded())
            tvConnection.setText(text);
    }

    private void log(String line) {
        if (!isAdded())
            return;
        logBuilder.append(line).append('\n');
        String[] lines = logBuilder.toString().split("\n", -1);
        if (lines.length > LOG_MAX_LINES) {
            logBuilder.setLength(0);
            int start = lines.length - LOG_MAX_LINES;
            for (int i = start; i < lines.length; i++)
                logBuilder.append(lines[i]).append('\n');
        }
        tvLog.setText(logBuilder.toString());
    }

    private void toast(String message) {
        if (isAdded())
            Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show();
    }

    /*
     * Подбор команд: отправляем кандидатов по одному и спрашиваем, что сделала машина.
     */
    private void showProbeDialog() {
        CarProfile profile = store.selected();
        if (profile == null || !profile.hasAddress()) {
            toast(getString(R.string.probe_need_car));
            addCar();
            return;
        }
        String[] labels = new String[PROBE_CANDIDATES.length];
        for (int i = 0; i < PROBE_CANDIDATES.length; i++)
            labels[i] = (i + 1) + ".  " + PROBE_CANDIDATES[i][0];
        View view = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_probe, null);
        ListView listView = view.findViewById(R.id.lv_probe);
        listView.setAdapter(new android.widget.ArrayAdapter<>(requireContext(),
                android.R.layout.simple_list_item_1, labels));
        final AlertDialog dialog = new AlertDialog.Builder(requireContext())
                .setTitle(R.string.probe_title)
                .setView(view)
                .setPositiveButton(R.string.probe_walk, (d, which) -> startProbeWalk())
                .setNeutralButton(R.string.probe_custom, (d, which) -> showCustomCommandDialog())
                .setNegativeButton(R.string.action_close, null)
                .create();
        listView.setOnItemClickListener((parent, itemView, position, id) -> {
            dialog.dismiss();
            probeOne(position);
        });
        dialog.show();
    }

    /**
     * Отправка произвольной последовательности: пригодится, когда байты уже известны
     * (например, сняты из HCI-лога официального приложения).
     */
    private void showCustomCommandDialog() {
        final EditText editText = new EditText(requireContext());
        editText.setHint(R.string.probe_custom_hint);
        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        new AlertDialog.Builder(requireContext())
                .setTitle(R.string.probe_custom_title)
                .setView(editText)
                .setPositiveButton(R.string.probe_custom_send, (dialog, which) -> {
                    String payload = editText.getText().toString().trim();
                    if (payload.isEmpty()) {
                        toast(getString(R.string.probe_custom_empty));
                        return;
                    }
                    runCommand(payload, payload);
                    handler.postDelayed(() -> askAssign(payload), 2500);
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void probeOne(int index) {
        String payload = PROBE_CANDIDATES[index][1];
        runCommand(getString(R.string.probe_label, index + 1), payload);
        handler.postDelayed(() -> askAssign(payload), 2500);
    }

    private void askAssign(final String payload) {
        if (!isAdded())
            return;
        final String[] slots = {
                getString(R.string.btn_unlock),
                getString(R.string.btn_lock),
                getString(R.string.btn_trunk),
                getString(R.string.btn_find),
                getString(R.string.probe_no_effect)
        };
        new AlertDialog.Builder(requireContext())
                .setTitle(R.string.probe_assign_title)
                .setItems(slots, (dialog, which) -> {
                    if (which < 0 || which > 3)
                        return;
                    CarProfile profile = store.selected();
                    if (profile == null)
                        return;
                    switch (which) {
                        case 0:
                            profile.cmdUnlock = payload;
                            break;
                        case 1:
                            profile.cmdLock = payload;
                            break;
                        case 2:
                            profile.cmdTrunk = payload;
                            break;
                        default:
                            profile.cmdFind = payload;
                            break;
                    }
                    store.save(profile);
                    refreshUi();
                    log("Назначено: " + slots[which] + " = " + payload);
                    toast(getString(R.string.probe_assigned, slots[which], payload));
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void startProbeWalk() {
        final AlertDialog progress = new AlertDialog.Builder(requireContext())
                .setTitle(R.string.probe_walk_title)
                .setMessage(getString(R.string.probe_walk_progress, 0, PROBE_CANDIDATES.length))
                .setNegativeButton(R.string.probe_stop, (dialog, which) -> stopProbeWalk())
                .setCancelable(false)
                .create();
        progress.show();
        probeIndex = 0;
        probeRunnable = new Runnable() {
            @Override
            public void run() {
                if (!isAdded() || probeIndex >= PROBE_CANDIDATES.length) {
                    if (progress.isShowing())
                        progress.dismiss();
                    probeRunnable = null;
                    log(getString(R.string.probe_finished));
                    return;
                }
                if (state != State.IDLE) { // предыдущая команда ещё идёт — подождать
                    handler.postDelayed(this, 1000);
                    return;
                }
                String[] candidate = PROBE_CANDIDATES[probeIndex];
                progress.setMessage(getString(R.string.probe_walk_progress, probeIndex + 1, PROBE_CANDIDATES.length)
                        + "\n" + candidate[0]);
                runCommand(getString(R.string.probe_label, probeIndex + 1), candidate[1]);
                probeIndex++;
                handler.postDelayed(this, PROBE_PAUSE_MS);
            }
        };
        handler.post(probeRunnable);
    }

    private void stopProbeWalk() {
        if (probeRunnable != null) {
            handler.removeCallbacks(probeRunnable);
            probeRunnable = null;
        }
        log("Перебор команд остановлен");
    }

    /*
     * Профили
     */
    private void chooseCar() {
        List<CarProfile> profiles = store.all();
        if (profiles.isEmpty()) {
            addCar();
            return;
        }
        String[] names = new String[profiles.size()];
        for (int i = 0; i < profiles.size(); i++) {
            CarProfile p = profiles.get(i);
            names[i] = p.name + "\n" + p.address;
        }
        new AlertDialog.Builder(requireContext())
                .setTitle(R.string.btn_choose_car)
                .setItems(names, (dialog, which) -> {
                    CarProfile p = profiles.get(which);
                    if (ownsConnection && connectedAddress != null && !connectedAddress.equals(p.address))
                        disconnect(null);
                    store.select(p.id);
                    refreshUi();
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void addCar() {
        getParentFragmentManager().beginTransaction()
                .replace(R.id.fragment, new DevicesFragment(), "devices")
                .addToBackStack("devices")
                .commit();
    }

    private void editCar(CarProfile profile) {
        ProfileEditDialog.show(this, profile, () -> {
            refreshUi();
            if (ownsConnection && connectedAddress != null) {
                CarProfile updated = store.selected();
                if (updated == null || !connectedAddress.equals(updated.address))
                    disconnect(null);
            }
        });
    }

    private void openTerminal() {
        CarProfile p = store.selected();
        if (p == null || !p.hasAddress()) {
            toast(getString(R.string.terminal_no_device));
            addCar();
            return;
        }
        Bundle args = new Bundle();
        args.putString("profile", p.id);
        Fragment fragment = new TerminalFragment();
        fragment.setArguments(args);
        getParentFragmentManager().beginTransaction()
                .replace(R.id.fragment, fragment, "terminal")
                .addToBackStack("terminal")
                .commit();
    }

    /*
     * Ключ доступа
     */
    private void showKeyDialog() {
        CarProfile p = store.selected();
        if (p == null) {
            toast(getString(R.string.no_car_for_key));
            return;
        }
        final String key = store.exportKey(p);
        final String text = getString(R.string.share_text, p.name, key);
        new AlertDialog.Builder(requireContext())
                .setTitle(R.string.key_title)
                .setMessage(text)
                .setPositiveButton(R.string.key_share, (dialog, which) -> {
                    Intent intent = new Intent(Intent.ACTION_SEND);
                    intent.setType("text/plain");
                    intent.putExtra(Intent.EXTRA_SUBJECT, p.name);
                    intent.putExtra(Intent.EXTRA_TEXT, text);
                    startActivity(Intent.createChooser(intent, getString(R.string.share_chooser)));
                })
                .setNeutralButton(R.string.key_copy, (dialog, which) -> {
                    android.content.ClipboardManager clipboard =
                            (android.content.ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("BLCK1", key));
                        toast(getString(R.string.key_copied));
                    }
                })
                .setNegativeButton(R.string.key_import, (dialog, which) -> importKeyDialog(""))
                .show();
    }

    public void importKeyDialog(String prefill) {
        EditText editText = new EditText(requireContext());
        editText.setHint("BLCK1:…");
        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        editText.setMinLines(3);
        editText.setMaxLines(6);
        editText.setText(prefill);
        if (prefill != null && !prefill.isEmpty())
            editText.setSelection(editText.getText().length());

        AlertDialog dialog = new AlertDialog.Builder(requireContext())
                .setTitle(R.string.key_import_title)
                .setMessage(R.string.key_import_hint)
                .setView(editText)
                .setPositiveButton(R.string.key_import, null)
                .setNeutralButton(R.string.key_paste, null)
                .setNegativeButton(R.string.action_cancel, null)
                .create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                android.content.ClipboardManager clipboard =
                        (android.content.ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null && clipboard.hasPrimaryClip()
                        && clipboard.getPrimaryClip() != null
                        && clipboard.getPrimaryClip().getItemCount() > 0) {
                    CharSequence clip = clipboard.getPrimaryClip().getItemAt(0).coerceToText(requireContext());
                    if (clip != null)
                        editText.setText(clip.toString());
                }
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                try {
                    CarProfile imported = store.parseKey(editText.getText().toString());
                    CarProfile existing = null;
                    for (CarProfile p : store.all()) {
                        if (p.address != null && p.address.equalsIgnoreCase(imported.address)) {
                            existing = p;
                            break;
                        }
                    }
                    if (existing != null) {
                        imported.id = existing.id;
                        if (imported.name == null || imported.name.trim().isEmpty())
                            imported.name = existing.name;
                    }
                    if (ownsConnection)
                        disconnect(null);
                    store.save(imported);
                    store.select(imported.id);
                    refreshUi();
                    toast(getString(R.string.key_imported, imported.name));
                    dialog.dismiss();
                } catch (IllegalArgumentException e) {
                    toast(getString(R.string.key_invalid, e.getMessage()));
                }
            });
        });
        dialog.show();
    }

    private void showAbout() {
        new AlertDialog.Builder(requireContext())
                .setTitle(R.string.about_title)
                .setMessage(R.string.about_message)
                .setPositiveButton(R.string.action_close, null)
                .show();
    }
}
