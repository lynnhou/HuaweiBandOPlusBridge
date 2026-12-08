package io.github.huaweiband2oplus.bridge.protocol;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;

import java.util.UUID;

/**
 * BLE GATT client for Huawei Band 9.
 * Connects to service 0000FE86, writes to 0000FE01, reads/notifies 0000FE02.
 */
public class HuaweiBleClient {
    private static final String TAG = "HuaweiBleClient";

    public interface DataCallback {
        void onPacketReceived(HuaweiPacket packet);
        void onConnected();
        void onDisconnected();
        void onError(String error);
    }

    private final Context context;
    private final DataCallback callback;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writeChar;
    private BluetoothGattCharacteristic readChar;
    private Handler handler;
    private HandlerThread handlerThread;
    private int encryptionCounter = 0;
    private byte[] sessionKey;
    private byte[] sessionIv;

    public HuaweiBleClient(Context context, DataCallback callback) {
        this.context = context.getApplicationContext();
        this.callback = callback;
    }

    public void startScan() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            callback.onError("BLUETOOTH_UNAVAILABLE");
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) != android.content.pm.PackageManager.PERMISSION_GRANTED
                || context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                callback.onError("PERMISSION_DENIED");
                return;
            }
        }
        // Use BluetoothLeScanner to find Huawei Band
        adapter.getBluetoothLeScanner().startScan(new ScanCallbackImpl());
    }

    private class ScanCallbackImpl extends android.bluetooth.le.ScanCallback {
        @Override
        public void onScanResult(int callbackType, android.bluetooth.le.ScanResult result) {
            BluetoothDevice device = result.getDevice();
            String name = device.getName();
            if (name == null) return;
            String lower = name.toLowerCase();
            for (String filter : HuaweiConstants.BAND_NAME_FILTERS) {
                if (lower.contains(filter)) {
                    Log.i(TAG, "Found band: " + name + " addr=" + device.getAddress());
                    android.bluetooth.le.ScanCallback sc = this;
                    BluetoothAdapter.getDefaultAdapter().getBluetoothLeScanner().stopScan(sc);
                    connect(device);
                    return;
                }
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            callback.onError("SCAN_FAILED:" + errorCode);
        }
    }

    public void connect(BluetoothDevice device) {
        handlerThread = new HandlerThread("HuaweiBle");
        handlerThread.start();
        handler = new Handler(handlerThread.getLooper());

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                callback.onError("BLUETOOTH_CONNECT_PERMISSION_DENIED");
                return;
            }
        }
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "GATT connected, discovering services");
                g.discoverServices();
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.i(TAG, "GATT disconnected");
                callback.onDisconnected();
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                callback.onError("SERVICE_DISCOVERY_FAILED:" + status);
                return;
            }
            BluetoothGattService service = g.getService(UUID.fromString(HuaweiConstants.UUID_SERVICE));
            if (service == null) {
                callback.onError("SERVICE_NOT_FOUND");
                return;
            }
            writeChar = service.getCharacteristic(UUID.fromString(HuaweiConstants.UUID_CHAR_WRITE));
            readChar = service.getCharacteristic(UUID.fromString(HuaweiConstants.UUID_CHAR_READ));
            if (writeChar == null || readChar == null) {
                callback.onError("CHARACTERISTIC_NOT_FOUND");
                return;
            }
            // Enable notify on read characteristic
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    callback.onError("PERMISSION_DENIED_NOTIFY");
                    return;
                }
            }
            g.setCharacteristicNotification(readChar, true);
            BluetoothGattDescriptor descriptor = readChar.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"));
            if (descriptor != null) {
                descriptor.setValue(new byte[]{0x01, 0x00});
                g.writeDescriptor(descriptor);
            }
            callback.onConnected();
            // Start initialization sequence
            sendLinkParams();
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic characteristic, int status) {
            // Write complete
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic characteristic) {
            byte[] data = characteristic.getValue();
            if (data == null || data.length < 7) return;
            HuaweiPacket pkt = HuaweiPacket.parse(data);
            if (pkt != null) {
                // Decrypt if needed
                if (pkt.payload.length > 0 && (pkt.payload[0] & 0xFF) == HuaweiConstants.TLV_ENCRYPT_FLAG) {
                    pkt.payload = decryptPayload(pkt.payload);
                }
                callback.onPacketReceived(pkt);
            }
        }
    };

    /**
     * Send LinkParams request (DeviceConfig service, command 0x01).
     */
    private void sendLinkParams() {
        // TLV: protocol version, fragment size, MTU, interval
        byte[] tlv = HuaweiPacket.buildTLV(new int[][] {
            {HuaweiConstants.TLV_PROTOCOL_VERSION, HuaweiConstants.PROTOCOL_VERSION},
            {HuaweiConstants.TLV_FRAGMENT_SIZE, HuaweiConstants.DEFAULT_FRAGMENT_SIZE & 0xFF},
            {HuaweiConstants.TLV_MTU, 247},
        });
        byte[] packet = HuaweiPacket.build(HuaweiConstants.SERVICE_DEVICE_CONFIG, HuaweiConstants.CMD_LINK_PARAMS, tlv);
        writePacket(packet);
    }

    /**
     * Write a packet to the band.
     */
    public void writePacket(byte[] data) {
        if (gatt == null || writeChar == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        }
        writeChar.setValue(data);
        writeChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        gatt.writeCharacteristic(writeChar);
    }

    /**
     * Send a FitnessData command to request step data.
     */
    public void requestStepData(long startTime, long endTime) {
        // First get count, then get data
        byte[] tlv = HuaweiPacket.buildTLV(new int[][] {
            {HuaweiConstants.TLV_STEP_START_TIME, (int)(startTime & 0xFFFFFFFF), (int)(startTime >> 32)},
        });
        byte[] packet = HuaweiPacket.build(HuaweiConstants.SERVICE_FITNESS_DATA, HuaweiConstants.CMD_GET_STEP_COUNT, tlv);
        writePacket(packet);
    }

    /**
     * Request sleep data.
     */
    public void requestSleepData(long startTime, long endTime) {
        byte[] tlv = HuaweiPacket.buildTLV(new int[][] {
            {HuaweiConstants.TLV_STEP_START_TIME, (int)(startTime & 0xFFFFFFFF)},
        });
        byte[] packet = HuaweiPacket.build(HuaweiConstants.SERVICE_FITNESS_DATA, HuaweiConstants.CMD_GET_SLEEP_COUNT, tlv);
        writePacket(packet);
    }

    /**
     * Enable continuous heart rate measurement.
     */
    public void enableAutoHeartRate() {
        byte[] tlv = HuaweiPacket.buildTLV(new int[][] {
            {0x01, 0x01},
        });
        byte[] packet = HuaweiPacket.build(HuaweiConstants.SERVICE_FITNESS_DATA, HuaweiConstants.CMD_ENABLE_AUTO_HR, tlv);
        writePacket(packet);
    }

    /**
     * Request battery level.
     */
    public void requestBatteryLevel() {
        byte[] tlv = HuaweiPacket.buildTLV(new int[][] {
            {0x01, 0x01},
        });
        byte[] packet = HuaweiPacket.build(HuaweiConstants.SERVICE_DEVICE_CONFIG, HuaweiConstants.CMD_BATTERY_LEVEL, tlv);
        writePacket(packet);
    }

    /**
     * Decrypt payload using session key.
     */
    private byte[] decryptPayload(byte[] encryptedPayload) {
        if (sessionKey == null || sessionIv == null) return encryptedPayload;
        // Payload format: [encryptFlag] [IV] [ciphertext]
        if (encryptedPayload.length < 18) return encryptedPayload;
        byte[] iv = new byte[16];
        System.arraycopy(encryptedPayload, 1, iv, 0, 16);
        int cipherLen = encryptedPayload.length - 17;
        byte[] cipherText = new byte[cipherLen];
        System.arraycopy(encryptedPayload, 17, cipherText, 0, cipherLen);
        byte[] decrypted = HuaweiCrypto.decryptGcm(sessionKey, iv, cipherText);
        return decrypted != null ? decrypted : encryptedPayload;
    }

    /**
     * Set session key after authentication.
     */
    public void setSessionKey(byte[] key, byte[] iv) {
        this.sessionKey = key;
        this.sessionIv = iv;
    }

    public void disconnect() {
        if (gatt != null) {
            gatt.disconnect();
            gatt.close();
            gatt = null;
        }
        if (handlerThread != null) {
            handlerThread.quitSafely();
            handlerThread = null;
        }
    }

}
