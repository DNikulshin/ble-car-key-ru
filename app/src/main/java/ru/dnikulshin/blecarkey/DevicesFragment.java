package ru.dnikulshin.blecarkey;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.ListFragment;

import java.util.ArrayList;

/**
 * Поиск модуля замка: BLE-сканирование и классический поиск одновременно.
 * В списке видно тип устройства (BLE / Classic) и уровень сигнала — по ним
 * проще найти безымянный модуль, стоя у машины.
 */
public class DevicesFragment extends ListFragment {

    private static final long SCAN_PERIOD = 12000;

    private final Handler stopHandler = new Handler();
    private final ScanCallback leScanCallback;
    private final Runnable stopCallback;
    private final BroadcastReceiver discoveryBroadcastReceiver;
    private final IntentFilter discoveryIntentFilter;

    private Menu menu;
    private BluetoothAdapter bluetoothAdapter;
    private final ArrayList<BluetoothUtil.Device> listItems = new ArrayList<>();
    private ArrayAdapter<BluetoothUtil.Device> listAdapter;
    private boolean scanning;
    ActivityResultLauncher<String[]> requestBluetoothPermissionLauncherForStartScan;
    ActivityResultLauncher<String> requestLocationPermissionLauncherForStartScan;

    public DevicesFragment() {
        leScanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                BluetoothDevice device = result.getDevice();
                if (device != null && getActivity() != null)
                    updateScan(device, result.getRssi(), ftkSerialOf(result));
            }

            @Override
            public void onScanFailed(int errorCode) {
                if (getActivity() != null)
                    getActivity().runOnUiThread(() -> setEmptyText(
                            (CharSequence) (getString(R.string.devices_scan_failed) + " (" + errorCode + ")")));
            }
        };
        discoveryBroadcastReceiver = new BroadcastReceiver() {
            @SuppressLint("MissingPermission")
            @Override
            public void onReceive(Context context, Intent intent) {
                if (BluetoothDevice.ACTION_FOUND.equals(intent.getAction())) {
                    BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    short rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE);
                    if (device != null && getActivity() != null)
                        getActivity().runOnUiThread(() -> updateScan(device, rssi, null));
                }
                if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(intent.getAction())) {
                    // классический поиск завершился сам — BLE-скан продолжает работать до таймера
                    if (getActivity() != null && bluetoothAdapter != null
                            && bluetoothAdapter.getBluetoothLeScanner() == null)
                        stopScan();
                }
            }
        };
        discoveryIntentFilter = new IntentFilter();
        discoveryIntentFilter.addAction(BluetoothDevice.ACTION_FOUND);
        discoveryIntentFilter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        stopCallback = this::stopScan;
        requestBluetoothPermissionLauncherForStartScan = registerForActivityResult(
                new ActivityResultContracts.RequestMultiplePermissions(),
                granted -> BluetoothUtil.onPermissionsResult(this, granted, this::startScan));
        requestLocationPermissionLauncherForStartScan = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(),
                granted -> {
                    if (granted) {
                        new Handler(Looper.getMainLooper()).postDelayed(this::startScan, 1);
                    } else {
                        new AlertDialog.Builder(getActivity())
                                .setTitle(getText(R.string.location_permission_title))
                                .setMessage(getText(R.string.location_permission_denied))
                                .setPositiveButton(android.R.string.ok, null)
                                .show();
                    }
                });
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setHasOptionsMenu(true);
        if (getActivity().getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH))
            bluetoothAdapter = BluetoothAdapter.getDefaultAdapter();
        listAdapter = new ArrayAdapter<BluetoothUtil.Device>(getActivity(), 0, listItems) {
            @NonNull
            @Override
            public View getView(int position, View view, @NonNull ViewGroup parent) {
                BluetoothUtil.Device device = listItems.get(position);
                if (view == null)
                    view = getActivity().getLayoutInflater().inflate(R.layout.device_list_item, parent, false);
                TextView text1 = view.findViewById(R.id.text1);
                TextView text2 = view.findViewById(R.id.text2);
                String deviceName = device.getName();
                boolean ftk = device.ftkSerial != null;
                if (deviceName == null || deviceName.isEmpty())
                    deviceName = ftk ? getString(R.string.ftk_box) : getString(R.string.devices_unnamed);
                text1.setText(ftk ? getString(R.string.ftk_box) + " · " + deviceName : deviceName);
                StringBuilder details = new StringBuilder();
                if (ftk)
                    details.append(getString(R.string.ftk_serial)).append(' ').append(device.ftkSerial).append("  ·  ");
                details.append(device.getDevice().getAddress());
                if (device.getDeviceType() == BluetoothDevice.DEVICE_TYPE_CLASSIC)
                    details.append("  ·  Classic");
                else if (device.getDeviceType() == BluetoothDevice.DEVICE_TYPE_LE
                        || device.getDeviceType() == BluetoothDevice.DEVICE_TYPE_DUAL)
                    details.append("  ·  BLE");
                if (device.getRssi() != Integer.MIN_VALUE && device.getRssi() != Short.MIN_VALUE)
                    details.append("  ·  ").append(device.getRssi()).append(" dBm");
                text2.setText(details.toString());
                return view;
            }
        };
    }

    @Override
    public void onActivityCreated(Bundle savedInstanceState) {
        super.onActivityCreated(savedInstanceState);
        setListAdapter(null);
        View header = getActivity().getLayoutInflater().inflate(R.layout.device_list_header, null, false);
        getListView().addHeaderView(header, null, false);
        setEmptyText(getString(R.string.devices_initializing));
        ((TextView) getListView().getEmptyView()).setTextSize(18);
        setListAdapter(listAdapter);
    }

    @Override
    public void onCreateOptionsMenu(@NonNull Menu menu, @NonNull MenuInflater inflater) {
        inflater.inflate(R.menu.menu_devices, menu);
        this.menu = menu;
        if (bluetoothAdapter == null) {
            menu.findItem(R.id.bt_settings).setEnabled(false);
            menu.findItem(R.id.ble_scan).setEnabled(false);
        } else if (!bluetoothAdapter.isEnabled()) {
            menu.findItem(R.id.ble_scan).setEnabled(false);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        getActivity().registerReceiver(discoveryBroadcastReceiver, discoveryIntentFilter);
        if (bluetoothAdapter == null) {
            setEmptyText(getString(R.string.devices_ble_unsupported));
        } else if (!bluetoothAdapter.isEnabled()) {
            setEmptyText(getString(R.string.devices_bluetooth_off));
            if (menu != null) {
                listItems.clear();
                listAdapter.notifyDataSetChanged();
                menu.findItem(R.id.ble_scan).setEnabled(false);
            }
        } else {
            setEmptyText(getString(R.string.devices_scan_hint));
            if (menu != null)
                menu.findItem(R.id.ble_scan).setEnabled(true);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        stopScan();
        getActivity().unregisterReceiver(discoveryBroadcastReceiver);
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        menu = null;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.ble_scan) {
            startScan();
            return true;
        } else if (id == R.id.ble_scan_stop) {
            stopScan();
            return true;
        } else if (id == R.id.bt_settings) {
            startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS));
            return true;
        } else {
            return super.onOptionsItemSelected(item);
        }
    }

    private void startScan() {
        if (scanning)
            return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!BluetoothUtil.hasPermissions(this, requestBluetoothPermissionLauncherForStartScan))
                return;
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (getActivity().checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                new AlertDialog.Builder(getActivity())
                        .setTitle(R.string.location_permission_title)
                        .setMessage(R.string.location_permission_grant)
                        .setPositiveButton(android.R.string.ok,
                                (dialog, which) -> requestLocationPermissionLauncherForStartScan.launch(Manifest.permission.ACCESS_FINE_LOCATION))
                        .show();
                return;
            }
            LocationManager locationManager = (LocationManager) getActivity().getSystemService(Context.LOCATION_SERVICE);
            boolean locationEnabled = false;
            try {
                locationEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER);
            } catch (Exception ignored) {
            }
            try {
                locationEnabled |= locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
            } catch (Exception ignored) {
            }
            if (!locationEnabled) {
                new AlertDialog.Builder(getActivity())
                        .setTitle(R.string.location_services_title)
                        .setMessage(R.string.location_services_message)
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
            }
        }

        scanning = true;
        listItems.clear();
        listAdapter.notifyDataSetChanged();
        setEmptyText(getString(R.string.devices_scanning));
        if (menu != null) {
            menu.findItem(R.id.ble_scan).setVisible(false);
            menu.findItem(R.id.ble_scan_stop).setVisible(true);
        }

        BluetoothLeScanner scanner = bluetoothAdapter.getBluetoothLeScanner();
        if (scanner != null) {
            new Thread(() -> scanner.startScan(leScanCallback), "startLeScan").start();
        }
        try {
            if (!bluetoothAdapter.isDiscovering())
                bluetoothAdapter.startDiscovery();
        } catch (Exception ignored) {
        }
        stopHandler.postDelayed(stopCallback, SCAN_PERIOD);
    }

    /** Серийный номер FTK-блока из Manufacturer Specific Data, если он там есть. */
    private static String ftkSerialOf(ScanResult result) {
        try {
            android.bluetooth.le.ScanRecord record = result.getScanRecord();
            if (record == null)
                return null;
            byte[] data = record.getManufacturerSpecificData(FtkProtocol.COMPANY_ID);
            if (data == null || data.length < 6)
                return null;
            return FtkProtocol.serial(data, 0);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressLint("MissingPermission")
    private void updateScan(BluetoothDevice device, int rssi, String ftkSerial) {
        if (!scanning)
            return;
        String address = device.getAddress();
        for (int i = 0; i < listItems.size(); i++) {
            BluetoothUtil.Device existing = listItems.get(i);
            if (existing.getDevice().getAddress().equals(address)) {
                if (rssi != Integer.MIN_VALUE && rssi < 0)
                    existing.rssi = rssi;
                if (existing.name == null || existing.name.isEmpty()) {
                    try {
                        existing.name = device.getName();
                    } catch (SecurityException ignored) {
                    }
                }
                if (existing.deviceType == BluetoothDevice.DEVICE_TYPE_UNKNOWN
                        && device.getType() != BluetoothDevice.DEVICE_TYPE_UNKNOWN)
                    existing.deviceType = device.getType();
                if (existing.ftkSerial == null && ftkSerial != null)
                    existing.ftkSerial = ftkSerial;
                listAdapter.notifyDataSetChanged();
                return;
            }
        }
        BluetoothUtil.Device item = new BluetoothUtil.Device(device, rssi);
        item.ftkSerial = ftkSerial;
        int pos = 0;
        while (pos < listItems.size() && listItems.get(pos).compareTo(item) < 0)
            pos++;
        listItems.add(pos, item);
        listAdapter.notifyDataSetChanged();
    }

    @SuppressLint("MissingPermission")
    private void stopScan() {
        if (!scanning)
            return;
        scanning = false;
        stopHandler.removeCallbacks(stopCallback);
        if (menu != null) {
            menu.findItem(R.id.ble_scan).setVisible(true);
            menu.findItem(R.id.ble_scan_stop).setVisible(false);
        }
        if (listItems.isEmpty())
            setEmptyText(getString(R.string.devices_none_found));
        BluetoothLeScanner scanner = bluetoothAdapter == null ? null : bluetoothAdapter.getBluetoothLeScanner();
        if (scanner != null) {
            try {
                scanner.stopScan(leScanCallback);
            } catch (Exception ignored) {
            }
        }
        try {
            if (bluetoothAdapter != null && bluetoothAdapter.isDiscovering())
                bluetoothAdapter.cancelDiscovery();
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onListItemClick(@NonNull ListView l, @NonNull View v, int position, long id) {
        stopScan();
        final BluetoothUtil.Device device = listItems.get(position - 1);
        @SuppressLint("MissingPermission") final String address = device.getDevice().getAddress();
        String suggested = device.ftkSerial != null
                ? getString(R.string.ftk_box) + " " + device.ftkSerial
                : device.getName() != null && !device.getName().isEmpty() ? device.getName() : address;

        final EditText editText = new EditText(requireContext());
        editText.setHint(R.string.add_car_name);
        editText.setText(suggested);
        editText.setSelection(editText.getText().length());

        new AlertDialog.Builder(requireContext())
                .setTitle(R.string.add_car_title)
                .setMessage(address + "\n\n" + getString(R.string.add_car_hint))
                .setView(editText)
                .setPositiveButton(R.string.action_save, (dialog, which) -> {
                    String name = editText.getText().toString().trim();
                    CarProfile profile = device.ftkSerial != null
                            ? CarProfile.createFtk(address, name)
                            : CarProfile.createDefault(address, name);
                    ProfileStore store = new ProfileStore(requireContext());
                    store.save(profile);
                    store.select(profile.id);
                    Toast.makeText(requireContext(), getString(R.string.add_car_done, profile.name), Toast.LENGTH_SHORT).show();
                    getParentFragmentManager().popBackStack();
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }
}
