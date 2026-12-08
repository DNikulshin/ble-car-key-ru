package ru.dnikulshin.blecarkey;

import android.app.AlertDialog;
import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.fragment.app.Fragment;

/**
 * Диалог настроек профиля: MAC, UUID, пакет авторизации и команды.
 *
 * Profile editor: MAC address, UUIDs, optional auth packet and command payloads.
 */
final class ProfileEditDialog {

    private ProfileEditDialog() {
    }

    static void show(Fragment fragment, CarProfile source, Runnable onChanged) {
        Context context = fragment.requireContext();
        final CarProfile profile = source.copy();
        View view = LayoutInflater.from(context).inflate(R.layout.dialog_profile, null);

        final EditText etName = view.findViewById(R.id.et_name);
        final EditText etAddress = view.findViewById(R.id.et_address);
        final EditText etService = view.findViewById(R.id.et_service);
        final EditText etWrite = view.findViewById(R.id.et_write);
        final EditText etNotify = view.findViewById(R.id.et_notify);
        final EditText etAuth = view.findViewById(R.id.et_auth);
        final EditText etUnlock = view.findViewById(R.id.et_unlock);
        final EditText etLock = view.findViewById(R.id.et_lock);
        final EditText etTrunk = view.findViewById(R.id.et_trunk);
        final EditText etFind = view.findViewById(R.id.et_find);
        final CheckBox cbAuto = view.findViewById(R.id.cb_auto_disconnect);
        final CheckBox cbResponse = view.findViewById(R.id.cb_write_response);
        final CheckBox cbFtk = view.findViewById(R.id.cb_ftk);
        final EditText etDeviceKey = view.findViewById(R.id.et_device_key);

        etName.setText(profile.name);
        etAddress.setText(profile.address);
        etService.setText(profile.serviceUuid);
        etWrite.setText(profile.writeUuid);
        etNotify.setText(profile.notifyUuid);
        etAuth.setText(profile.auth);
        etUnlock.setText(profile.cmdUnlock);
        etLock.setText(profile.cmdLock);
        etTrunk.setText(profile.cmdTrunk);
        etFind.setText(profile.cmdFind);
        cbAuto.setChecked(profile.autoDisconnect);
        cbResponse.setChecked(profile.writeResponse);
        cbFtk.setChecked(profile.isFtk());
        etDeviceKey.setText(profile.deviceKey);

        // FTK-блок: UUID фиксированы протоколом, команды-байты не нужны
        cbFtk.setOnCheckedChangeListener((button, checked) -> {
            if (checked) {
                etService.setText(FtkProtocol.SERVICE.toString());
                etWrite.setText(FtkProtocol.DATA.toString());
                etNotify.setText(FtkProtocol.DATA.toString());
            } else if (FtkProtocol.SERVICE.toString().equals(etService.getText().toString().trim())) {
                etService.setText(CarProfile.DEFAULT_SERVICE);
                etWrite.setText(CarProfile.DEFAULT_WRITE);
                etNotify.setText("");
            }
        });

        Button deriveKey = view.findViewById(R.id.btn_derive_key);
        deriveKey.setOnClickListener(v -> showDeriveKeyDialog(context, etDeviceKey));

        final AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(R.string.profile_title)
                .setView(view)
                .setPositiveButton(R.string.action_save, null)
                .setNegativeButton(R.string.action_cancel, null)
                .setNeutralButton(R.string.action_delete, null)
                .create();

        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String name = etName.getText().toString().trim();
                String address = etAddress.getText().toString().trim().toUpperCase();
                if (name.isEmpty()) {
                    Toast.makeText(context, R.string.error_name_required, Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!address.isEmpty() && !address.matches("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")) {
                    Toast.makeText(context, R.string.error_address_invalid, Toast.LENGTH_SHORT).show();
                    return;
                }
                String service = etService.getText().toString().trim();
                String write = etWrite.getText().toString().trim();
                if (CarProfile.parseUuid(service) == null || CarProfile.parseUuid(write) == null) {
                    Toast.makeText(context, R.string.error_uuid_invalid, Toast.LENGTH_SHORT).show();
                    return;
                }
                profile.name = name;
                profile.address = address;
                profile.serviceUuid = service;
                profile.writeUuid = write;
                profile.notifyUuid = etNotify.getText().toString().trim();
                profile.auth = etAuth.getText().toString().trim();
                profile.cmdUnlock = etUnlock.getText().toString().trim();
                profile.cmdLock = etLock.getText().toString().trim();
                profile.cmdTrunk = etTrunk.getText().toString().trim();
                profile.cmdFind = etFind.getText().toString().trim();
                profile.autoDisconnect = cbAuto.isChecked();
                profile.writeResponse = cbResponse.isChecked();
                profile.transport = cbFtk.isChecked() ? FtkProtocol.TRANSPORT_FTK : FtkProtocol.TRANSPORT_UART;
                profile.deviceKey = etDeviceKey.getText().toString().trim().replace(" ", "");
                if (!profile.deviceKey.isEmpty() && profile.deviceKeyOrNull() == null) {
                    Toast.makeText(context, R.string.error_device_key_invalid, Toast.LENGTH_SHORT).show();
                    return;
                }
                new ProfileStore(context).save(profile);
                if (onChanged != null)
                    onChanged.run();
                dialog.dismiss();
            });

            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v ->
                    new AlertDialog.Builder(context)
                            .setTitle(R.string.delete_title)
                            .setMessage(R.string.delete_message)
                            .setPositiveButton(R.string.action_delete, (confirm, which) -> {
                                new ProfileStore(context).delete(profile.id);
                                if (onChanged != null)
                                    onChanged.run();
                                dialog.dismiss();
                            })
                            .setNegativeButton(R.string.action_cancel, null)
                            .show());
        });

        dialog.show();
    }

    /** Ключ официального приложения: AES-128-ECB(пароль, серийный номер). */
    private static void showDeriveKeyDialog(Context context, final EditText target) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * context.getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad / 2, pad, 0);

        final EditText password = new EditText(context);
        password.setHint(R.string.ftk_derive_password);
        password.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        layout.addView(password);

        final EditText serial = new EditText(context);
        serial.setHint(R.string.ftk_derive_serial);
        serial.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        layout.addView(serial);

        new AlertDialog.Builder(context)
                .setTitle(R.string.ftk_derive_title)
                .setMessage(R.string.ftk_derive_message)
                .setView(layout)
                .setPositiveButton(R.string.action_save, (dialog, which) -> {
                    try {
                        byte[] key = FtkProtocol.deriveVendorKey(
                                password.getText().toString(), serial.getText().toString());
                        String hex = FtkProtocol.hex(key);
                        target.setText(hex);
                        Toast.makeText(context, context.getString(R.string.ftk_derive_done, hex),
                                Toast.LENGTH_LONG).show();
                    } catch (Exception e) {
                        Toast.makeText(context, context.getString(R.string.ftk_derive_error,
                                String.valueOf(e.getMessage())), Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }
}
