package ru.dnikulshin.blecarkey;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.io.IOException;
import java.security.InvalidParameterException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * BLE-соединение в виде сокета: connect / write / disconnect, входящие данные
 * и статусы уходят в SerialListener.
 *
 * Отличия от апстрима SimpleBluetoothLeTerminal:
 *  - UUID сервиса и характеристики записи задаются профилем автомобиля;
 *  - если UUID не заданы, характеристика подбирается автоматически
 *    (CC254x FFE1, nRF UART, затем любая writable-характеристика);
 *  - уведомления необязательны: блоки ЦЗ часто имеют только запись;
 *  - запись через новый API Android 13+ (writeCharacteristic с байтами и типом);
 *  - список найденных сервисов доступен для показа в терминале.
 */
@SuppressLint("MissingPermission") // various BluetoothGatt, BluetoothDevice methods
class SerialSocket extends BluetoothGattCallback {

    private static final UUID BLUETOOTH_LE_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final UUID BLUETOOTH_LE_CC254X_SERVICE = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb");
    private static final UUID BLUETOOTH_LE_CC254X_CHAR = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb");
    private static final UUID BLUETOOTH_LE_NRF_SERVICE = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID BLUETOOTH_LE_NRF_CHAR_RX = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID BLUETOOTH_LE_NRF_CHAR_TX = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e");

    private static final UUID GENERIC_ACCESS = UUID.fromString("00001800-0000-1000-8000-00805f9b34fb");
    private static final UUID GENERIC_ATTRIBUTE = UUID.fromString("00001801-0000-1000-8000-00805f9b34fb");
    private static final UUID DEVICE_INFORMATION = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb");

    private static final int MAX_MTU = 512;
    private static final int DEFAULT_MTU = 23;
    private static final String TAG = "SerialSocket";

    private final ArrayList<byte[]> writeBuffer;
    private final IntentFilter pairingIntentFilter;
    private final BroadcastReceiver pairingBroadcastReceiver;
    private final BroadcastReceiver disconnectBroadcastReceiver;

    private final Context context;
    private final UUID preferredServiceUuid;
    private final UUID preferredWriteUuid;
    private final UUID preferredNotifyUuid;
    private final boolean preferWriteResponse;
    private final int requestedMtu;

    private SerialListener listener;
    private BluetoothDevice device;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic readCharacteristic, writeCharacteristic;
    private List<BluetoothGattService> discoveredServices = new ArrayList<>();

    private boolean writePending;
    private boolean canceled;
    private boolean connected;
    private boolean connectFinished;
    private int writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
    private int payloadSize = DEFAULT_MTU - 3;

    SerialSocket(Context context, BluetoothDevice device) {
        this(context, device, null, null, null, false);
    }

    SerialSocket(Context context, BluetoothDevice device,
                 UUID serviceUuid, UUID writeUuid, UUID notifyUuid, boolean writeResponse) {
        this(context, device, serviceUuid, writeUuid, notifyUuid, writeResponse, MAX_MTU);
    }

    SerialSocket(Context context, BluetoothDevice device,
                 UUID serviceUuid, UUID writeUuid, UUID notifyUuid, boolean writeResponse, int mtu) {
        if (context instanceof Activity)
            throw new InvalidParameterException("expected non UI context");
        this.context = context;
        this.device = device;
        this.preferredServiceUuid = serviceUuid;
        this.preferredWriteUuid = writeUuid;
        this.preferredNotifyUuid = notifyUuid;
        this.preferWriteResponse = writeResponse;
        this.requestedMtu = mtu <= 0 ? MAX_MTU : mtu;
        writeBuffer = new ArrayList<>();
        pairingIntentFilter = new IntentFilter();
        pairingIntentFilter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        pairingIntentFilter.addAction(BluetoothDevice.ACTION_PAIRING_REQUEST);
        pairingBroadcastReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                onPairingBroadcastReceive(context, intent);
            }
        };
        disconnectBroadcastReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (listener != null)
                    listener.onSerialIoError(new IOException("соединение прервано"));
                disconnect();
            }
        };
    }

    String getName() {
        return device != null && device.getName() != null ? device.getName() : device != null ? device.getAddress() : "";
    }

    boolean isConnected() {
        return connected;
    }

    void disconnect() {
        Log.d(TAG, "disconnect");
        listener = null;
        device = null;
        canceled = true;
        connected = false;
        synchronized (writeBuffer) {
            writePending = false;
            writeBuffer.clear();
        }
        readCharacteristic = null;
        writeCharacteristic = null;
        if (gatt != null) {
            try {
                gatt.disconnect();
            } catch (Exception ignored) {
            }
            try {
                gatt.close();
            } catch (Exception ignored) {
            }
            gatt = null;
        }
        try {
            context.unregisterReceiver(pairingBroadcastReceiver);
        } catch (Exception ignored) {
        }
        try {
            context.unregisterReceiver(disconnectBroadcastReceiver);
        } catch (Exception ignored) {
        }
    }

    /**
     * connect-success and most connect-errors are returned asynchronously to listener
     */
    void connect(SerialListener listener) throws IOException {
        if (connected || gatt != null)
            throw new IOException("already connected");
        canceled = false;
        connectFinished = false;
        this.listener = listener;
        ContextCompat.registerReceiver(context, disconnectBroadcastReceiver,
                new IntentFilter(Constants.INTENT_ACTION_DISCONNECT), ContextCompat.RECEIVER_NOT_EXPORTED);
        Log.d(TAG, "connect " + device);
        context.registerReceiver(pairingBroadcastReceiver, pairingIntentFilter);
        if (Build.VERSION.SDK_INT < 23) {
            gatt = device.connectGatt(context, false, this);
        } else {
            gatt = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE);
        }
        if (gatt == null)
            throw new IOException("connectGatt failed");
    }

    private void onPairingBroadcastReceive(Context context, Intent intent) {
        BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        if (device == null || !device.equals(this.device))
            return;
        if (BluetoothDevice.ACTION_PAIRING_REQUEST.equals(intent.getAction())) {
            Log.d(TAG, "pairing request");
            onSerialConnectError(new IOException(context.getString(R.string.pairing_request)));
        }
    }

    @Override
    public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
        if (newState == BluetoothProfile.STATE_CONNECTED) {
            Log.d(TAG, "connect status " + status + ", discoverServices");
            if (!gatt.discoverServices())
                onSerialConnectError(new IOException("discoverServices failed"));
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            if (connected)
                onSerialIoError(new IOException("gatt status " + status));
            else
                onSerialConnectError(new IOException("gatt status " + status));
        } else {
            Log.d(TAG, "unknown connect state " + newState + " " + status);
        }
    }

    @Override
    public void onServicesDiscovered(BluetoothGatt gatt, int status) {
        Log.d(TAG, "servicesDiscovered, status " + status);
        if (canceled)
            return;
        discoveredServices = new ArrayList<>(gatt.getServices());
        if (!selectCharacteristics(gatt))
            return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && gatt.requestMtu(requestedMtu)) {
            return; // продолжение в onMtuChanged
        }
        finishConnect(gatt);
    }

    @Override
    public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
        Log.d(TAG, "mtu size " + mtu + ", status=" + status);
        if (status == BluetoothGatt.GATT_SUCCESS && mtu > DEFAULT_MTU)
            payloadSize = mtu - 3;
        finishConnect(gatt);
    }

    /**
     * Подбор характеристики записи и (необязательной) характеристики уведомлений.
     */
    private boolean selectCharacteristics(BluetoothGatt gatt) {
        readCharacteristic = null;
        writeCharacteristic = null;

        if (preferredWriteUuid != null) {
            writeCharacteristic = findCharacteristic(gatt, preferredServiceUuid, preferredWriteUuid);
            if (writeCharacteristic == null) {
                onSerialConnectError(new IOException("не найдена характеристика записи " + preferredWriteUuid));
                return false;
            }
            if (preferredNotifyUuid != null) {
                readCharacteristic = findCharacteristic(gatt, preferredServiceUuid, preferredNotifyUuid);
            } else {
                readCharacteristic = findNotifyCharacteristic(gatt, preferredServiceUuid);
            }
        } else {
            BluetoothGattService cc254x = gatt.getService(BLUETOOTH_LE_CC254X_SERVICE);
            if (cc254x != null && cc254x.getCharacteristic(BLUETOOTH_LE_CC254X_CHAR) != null) {
                writeCharacteristic = cc254x.getCharacteristic(BLUETOOTH_LE_CC254X_CHAR);
                readCharacteristic = writeCharacteristic;
            } else {
                BluetoothGattService nrf = gatt.getService(BLUETOOTH_LE_NRF_SERVICE);
                if (nrf != null && nrf.getCharacteristic(BLUETOOTH_LE_NRF_CHAR_RX) != null) {
                    writeCharacteristic = nrf.getCharacteristic(BLUETOOTH_LE_NRF_CHAR_RX);
                    readCharacteristic = nrf.getCharacteristic(BLUETOOTH_LE_NRF_CHAR_TX);
                }
            }
            if (writeCharacteristic == null) {
                // Любая writable-характеристика, предпочитая сервис с уведомлениями
                for (BluetoothGattService service : gatt.getServices()) {
                    if (isStandardService(service.getUuid()))
                        continue;
                    BluetoothGattCharacteristic writable = findWritable(service);
                    if (writable == null)
                        continue;
                    BluetoothGattCharacteristic notify = findNotifyCharacteristic(service);
                    if (notify != null || writeCharacteristic == null) {
                        writeCharacteristic = writable;
                        readCharacteristic = notify;
                    }
                    if (notify != null)
                        break;
                }
            }
        }

        if (writeCharacteristic == null) {
            onSerialConnectError(new IOException("не найдена характеристика для записи — откройте терминал и проверьте UUID"));
            return false;
        }
        if (readCharacteristic == writeCharacteristic)
            readCharacteristic = writeCharacteristic;
        writeType = chooseWriteType(writeCharacteristic);
        Log.d(TAG, "write characteristic " + writeCharacteristic.getUuid() + ", notify " +
                (readCharacteristic != null ? readCharacteristic.getUuid() : "нет"));
        return true;
    }

    private static boolean isStandardService(UUID uuid) {
        return GENERIC_ACCESS.equals(uuid) || GENERIC_ATTRIBUTE.equals(uuid) || DEVICE_INFORMATION.equals(uuid);
    }

    private static BluetoothGattCharacteristic findWritable(BluetoothGattService service) {
        for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
            int p = c.getProperties();
            if ((p & (BluetoothGattCharacteristic.PROPERTY_WRITE
                    | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0)
                return c;
        }
        return null;
    }

    private static BluetoothGattCharacteristic findNotifyCharacteristic(BluetoothGattService service) {
        if (service == null)
            return null;
        for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
            int p = c.getProperties();
            if ((p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY
                    | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0)
                return c;
        }
        return null;
    }

    private static BluetoothGattCharacteristic findNotifyCharacteristic(BluetoothGatt gatt, UUID serviceUuid) {
        if (serviceUuid != null) {
            BluetoothGattCharacteristic c = findNotifyCharacteristic(gatt.getService(serviceUuid));
            if (c != null)
                return c;
        }
        for (BluetoothGattService service : gatt.getServices()) {
            if (isStandardService(service.getUuid()))
                continue;
            BluetoothGattCharacteristic c = findNotifyCharacteristic(service);
            if (c != null)
                return c;
        }
        return null;
    }

    private static BluetoothGattCharacteristic findCharacteristic(BluetoothGatt gatt, UUID serviceUuid, UUID charUuid) {
        if (serviceUuid != null) {
            BluetoothGattService service = gatt.getService(serviceUuid);
            return service != null ? service.getCharacteristic(charUuid) : null;
        }
        for (BluetoothGattService service : gatt.getServices()) {
            BluetoothGattCharacteristic c = service.getCharacteristic(charUuid);
            if (c != null)
                return c;
        }
        return null;
    }

    private int chooseWriteType(BluetoothGattCharacteristic c) {
        int props = c.getProperties();
        boolean canRespond = (props & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0;
        boolean noResponse = (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
        if (preferWriteResponse && canRespond)
            return BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        if (!preferWriteResponse && noResponse)
            return BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        return canRespond ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
    }

    private void finishConnect(BluetoothGatt gatt) {
        if (canceled || connectFinished)
            return;
        connectFinished = true;
        if (readCharacteristic == null) {
            connected = true;
            onSerialConnect();
            return;
        }
        try {
            if (!gatt.setCharacteristicNotification(readCharacteristic, true)) {
                // некоторые блоки не дают подписку — продолжаем без уведомлений
                Log.d(TAG, "no notification for read characteristic");
                readCharacteristic = null;
                connected = true;
                onSerialConnect();
                return;
            }
        } catch (Exception e) {
            Log.d(TAG, "setCharacteristicNotification failed: " + e);
            readCharacteristic = null;
            connected = true;
            onSerialConnect();
            return;
        }
        BluetoothGattDescriptor descriptor = readCharacteristic.getDescriptor(BLUETOOTH_LE_CCCD);
        if (descriptor == null) {
            Log.d(TAG, "no CCCD descriptor");
            readCharacteristic = null;
            connected = true;
            onSerialConnect();
            return;
        }
        int readProperties = readCharacteristic.getProperties();
        byte[] value;
        if ((readProperties & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
            value = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
        } else {
            value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
        }
        boolean started;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            started = gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS;
        } else {
            descriptor.setValue(value);
            started = gatt.writeDescriptor(descriptor);
        }
        if (!started) {
            // уведомления не включились, но запись обычно работает
            Log.d(TAG, "writing CCCD failed, continue without notifications");
            connected = true;
            onSerialConnect();
        }
        // продолжение в onDescriptorWrite
    }

    @Override
    public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
        if (canceled)
            return;
        if (descriptor.getCharacteristic() == readCharacteristic) {
            Log.d(TAG, "descriptor written, status=" + status);
            connected = true;
            onSerialConnect();
        }
    }

    @Override
    public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
        if (canceled || characteristic != readCharacteristic)
            return;
        byte[] data = characteristic.getValue();
        if (data != null)
            onSerialRead(data);
    }

    /**
     * write: очередь, разбиение по MTU, тип записи из профиля
     */
    void write(byte[] data) throws IOException {
        if (canceled || !connected || writeCharacteristic == null)
            throw new IOException("not connected");
        byte[] data0;
        synchronized (writeBuffer) {
            data0 = data.length <= payloadSize ? data : Arrays.copyOfRange(data, 0, payloadSize);
            if (!writePending && writeBuffer.isEmpty()) {
                writePending = true;
            } else {
                writeBuffer.add(data0);
                data0 = null;
            }
            if (data.length > payloadSize) {
                for (int i = 1; i < (data.length + payloadSize - 1) / payloadSize; i++) {
                    int from = i * payloadSize;
                    int to = Math.min(from + payloadSize, data.length);
                    writeBuffer.add(Arrays.copyOfRange(data, from, to));
                }
            }
        }
        if (data0 != null && !startWrite(data0))
            onSerialIoError(new IOException("write failed"));
    }

    private boolean startWrite(byte[] data) {
        if (gatt == null || writeCharacteristic == null)
            return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            return gatt.writeCharacteristic(writeCharacteristic, data, writeType) == BluetoothStatusCodes.SUCCESS;
        writeCharacteristic.setWriteType(writeType);
        writeCharacteristic.setValue(data);
        return gatt.writeCharacteristic(writeCharacteristic);
    }

    @Override
    public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
        if (canceled || !connected || writeCharacteristic == null)
            return;
        if (status != BluetoothGatt.GATT_SUCCESS) {
            onSerialIoError(new IOException("write failed, status " + status));
            return;
        }
        if (characteristic == writeCharacteristic)
            writeNext();
    }

    private void writeNext() {
        final byte[] data;
        synchronized (writeBuffer) {
            if (!writeBuffer.isEmpty()) {
                writePending = true;
                data = writeBuffer.remove(0);
            } else {
                writePending = false;
                data = null;
            }
        }
        if (data != null && !startWrite(data))
            onSerialIoError(new IOException("write failed"));
    }

    /**
     * Короткая строка о выбранных характеристиках для журнала гаража.
     */
    String getConnectionSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("Запись: ").append(writeCharacteristic == null ? "—" : shortUuid(writeCharacteristic.getUuid()));
        sb.append(", уведомления: ").append(readCharacteristic == null ? "нет" : shortUuid(readCharacteristic.getUuid()));
        return sb.toString();
    }

    /**
     * Текстовый дамп сервисов и характеристик для экрана терминала.
     */
    String describeServices() {
        StringBuilder sb = new StringBuilder();
        if (discoveredServices.isEmpty()) {
            sb.append("Сервисы ещё не получены\n");
            return sb.toString();
        }
        sb.append("Найдено сервисов: ").append(discoveredServices.size()).append('\n');
        for (BluetoothGattService service : discoveredServices) {
            sb.append("Сервис ").append(shortUuid(service.getUuid())).append(" · ").append(service.getUuid()).append('\n');
            for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
                sb.append("  ").append(shortUuid(c.getUuid())).append("  [")
                        .append(properties(c.getProperties())).append("]\n");
            }
        }
        sb.append("Запись: ").append(writeCharacteristic == null ? "не выбрана"
                : shortUuid(writeCharacteristic.getUuid()) + " · " + writeCharacteristic.getUuid()).append('\n');
        sb.append("Уведомления: ").append(readCharacteristic == null ? "нет"
                : shortUuid(readCharacteristic.getUuid())).append('\n');
        return sb.toString();
    }

    private static String shortUuid(UUID uuid) {
        String s = uuid.toString().toUpperCase();
        if (s.startsWith("0000") && s.endsWith("-0000-1000-8000-00805F9B34FB"))
            return "0x" + s.substring(4, 8);
        return s;
    }

    private static String properties(int props) {
        StringBuilder sb = new StringBuilder();
        if ((props & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) sb.append("W ");
        if ((props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) sb.append("WNR ");
        if ((props & BluetoothGattCharacteristic.PROPERTY_READ) != 0) sb.append("R ");
        if ((props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) sb.append("N ");
        if ((props & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) sb.append("I ");
        return sb.toString().trim();
    }

    private void onSerialConnect() {
        if (listener != null)
            listener.onSerialConnect();
    }

    private void onSerialConnectError(Exception e) {
        canceled = true;
        if (listener != null)
            listener.onSerialConnectError(e);
    }

    private void onSerialRead(byte[] data) {
        if (listener != null)
            listener.onSerialRead(data);
    }

    private void onSerialIoError(Exception e) {
        writePending = false;
        canceled = true;
        if (listener != null)
            listener.onSerialIoError(e);
    }
}
