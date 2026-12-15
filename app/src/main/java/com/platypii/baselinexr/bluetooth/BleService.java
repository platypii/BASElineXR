package com.platypii.baselinexr.bluetooth;

import static com.platypii.baselinexr.RequestCodes.RC_BLUE_ENABLE;
import static com.platypii.baselinexr.bluetooth.BluetoothState.BT_CONNECTED;
import static com.platypii.baselinexr.bluetooth.BluetoothState.BT_CONNECTING;
import static com.platypii.baselinexr.bluetooth.BluetoothState.BT_SCANNING;
import static com.platypii.baselinexr.bluetooth.BluetoothState.BT_STARTING;
import static com.platypii.baselinexr.bluetooth.BluetoothState.BT_STATES;
import static com.platypii.baselinexr.bluetooth.BluetoothState.BT_STOPPED;
import static com.platypii.baselinexr.bluetooth.BluetoothState.BT_STOPPING;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.content.Intent;
import android.os.Handler;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.platypii.baselinexr.Permissions;
import com.platypii.baselinexr.events.BluetoothEvent;
import com.platypii.baselinexr.util.Exceptions;
import com.welie.blessed.BluetoothCentralManager;
import com.welie.blessed.BluetoothCentralManagerCallback;
import com.welie.blessed.BluetoothPeripheral;
import com.welie.blessed.HciStatus;

import org.greenrobot.eventbus.EventBus;

/**
 * BLE handler for scanning and connecting to bluetooth LE devices.
 */
public class BleService {
    private static final String TAG = "BleService";

    // Bluetooth state
    public int bluetoothState = BT_STOPPED;

    @Nullable
    private Activity activity;
    @Nullable
    private BluetoothCentralManager central;

    private final Handler handler = new Handler();

    @NonNull
    private final BleProtocol[] protocols;

    @Nullable
    private BluetoothPeripheral currentPeripheral;

    private boolean hasDiscovered = false;

    public BleService(@NonNull BleProtocol... protocols) {
        this.protocols = protocols;
    }

    public void start(@NonNull Activity activity) {
        this.activity = activity;
        if (BluetoothState.started(bluetoothState)) {
            Exceptions.report(new IllegalStateException("BLE started twice"));
            return;
        }
        Log.i(TAG, "Starting BLE service");
        setState(BT_STARTING);
        if (activity == null) {
            Exceptions.report(new NullPointerException("activity should not be null"));
            return;
        }
        
        // Set context on protocols that need it for preferences
        for (BleProtocol protocol : protocols) {
            if (protocol instanceof Flysight2Protocol) {
                ((Flysight2Protocol) protocol).setContext(activity.getApplicationContext());
            }
        }
        
        central = new BluetoothCentralManager(activity.getApplicationContext(), bluetoothCentralManagerCallback, handler);

        final BluetoothAdapter bluetoothAdapter = BluetoothAdapter.getDefaultAdapter();
        if (bluetoothAdapter.isEnabled()) {
            scanIfPermitted(activity);
        } else {
            // Turn on bluetooth
            Log.i(TAG, "Requesting to turn on bluetooth");
            final Intent enableBluetoothIntent = new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE);
            activity.startActivityForResult(enableBluetoothIntent, RC_BLUE_ENABLE);
        }
    }

    /**
     * Check if bluetooth permissions are granted, and then scan().
     */
    private void scanIfPermitted(@NonNull Activity activity) {
        if (activity == null) {
            Exceptions.report(new NullPointerException("activity should not be null"));
        } else if (Permissions.hasBluetoothPermissions(activity)) {
            Permissions.requestBluetoothPermissions(activity);
            Log.d(TAG, "Bluetooth permitted, starting scan");
            try {
                scan();
            } catch (SecurityException e) {
                Log.e(TAG, "Permission exception while bluetooth scanning", e);
                Exceptions.report(e);
            }
        } else {
            Log.w(TAG, "Bluetooth permission required");
            Permissions.requestBluetoothPermissions(activity);
        }
    }

    /**
     * Scan for bluetooth peripherals
     */
    private void scan() {
        // Don't scan if already connected or connecting
        if (bluetoothState == BT_CONNECTED) {
            Log.w(TAG, "Not scanning - already connected to " + (currentPeripheral != null ? currentPeripheral.getAddress() : "unknown"));
            return;
        }
        if (bluetoothState == BT_CONNECTING) {
            Log.w(TAG, "Not scanning - connection in progress");
            return;
        }
        setState(BT_SCANNING);
        // Scan for peripherals with a certain service UUIDs
        central.startPairingPopupHack();
        Log.i(TAG, "Scanning for ble devices");
        // TODO: Check for permissions
        central.scanForPeripherals(); // TODO: filter with services
    }

    // Callback for bluetooth central
    private final BluetoothCentralManagerCallback bluetoothCentralManagerCallback = new BluetoothCentralManagerCallback() {

        @Override
        public void onConnectedPeripheral(@NonNull BluetoothPeripheral peripheral) {
            currentPeripheral = peripheral;
            Log.i(TAG, "BLE connected " + peripheral.getAddress() + " " + peripheral.getName());
            setState(BT_CONNECTED);
        }

        @Override
        public void onConnectionFailed(@NonNull BluetoothPeripheral peripheral, @NonNull final HciStatus status) {
            Log.e(TAG, "BLE connection failed " + peripheral.getAddress() + " " + peripheral.getName() + " status=" + status);
            // Don't try to reconnect if we're already stopped
            if (bluetoothState == BT_STOPPED || bluetoothState == BT_STOPPING || activity == null) {
                Log.i(TAG, "Not restarting scan after connection failure - BLE service is stopped");
                return;
            }
            scanIfPermitted(activity); // start over
        }

        @Override
        public void onDisconnectedPeripheral(@NonNull final BluetoothPeripheral peripheral, @NonNull final HciStatus status) {
            Log.i(TAG, "BLE disconnected " + peripheral.getAddress() + " " + peripheral.getName() + " with status " + status);
            currentPeripheral = null;
            
            // Don't try to reconnect if we're already stopped (e.g., headset went to sleep)
            if (bluetoothState == BT_STOPPED || bluetoothState == BT_STOPPING) {
                Log.i(TAG, "Not restarting scan - BLE service is stopped");
                return;
            }
            
            // Reset state so scan() doesn't think we're still connected
            setState(BT_STARTING);
            // Go back to searching
            if (activity != null) {
                Log.i(TAG, "Restarting scan after disconnect");
                scanIfPermitted(activity);
            } else {
                Log.w(TAG, "Cannot restart scan - activity is null");
            }
        }

        @Override
        public void onDiscoveredPeripheral(@NonNull BluetoothPeripheral peripheral, @NonNull ScanResult scanResult) {
            // Only process discoveries when actively scanning
            if (bluetoothState != BT_SCANNING) {
                Log.w(TAG, "Ignoring discovered peripheral - not scanning (state=" + BluetoothState.BT_STATES[bluetoothState] + ")");
                return;
            }
            if (!hasDiscovered) {
                Log.i(TAG, "Discovered first bluetooth peripheral");
                hasDiscovered = true;
            }
            Log.d(TAG, "Discovered: " + peripheral.getAddress() + " " + peripheral.getName());

            // TODO: Check for bluetooth connect permission
            final ScanRecord record = scanResult.getScanRecord();
            final String deviceName = peripheral.getName();
            for (BleProtocol protocol : protocols) {
                if (protocol.canParse(peripheral, record)) {
                    Log.i(TAG, protocol + " device found, connecting to: " + deviceName);
                    connect(peripheral, protocol);
                    return;  // Only connect to first matching device
                }
            }
        }

        @Override
        public void onBluetoothAdapterStateChanged(int state) {
            Log.i(TAG, "bluetooth adapter changed state to " + state);
            if (state == BluetoothAdapter.STATE_ON) {
                // Bluetooth is on now, start scanning again
                start(activity);
            }
        }
    };

    private void connect(@NonNull BluetoothPeripheral peripheral, @NonNull BleProtocol protocol) {
        if (bluetoothState != BT_SCANNING) {
            Log.e(TAG, "Cannot connect - invalid BLE state: " + BluetoothState.BT_STATES[bluetoothState]);
            return;
        }
        Log.i(TAG, "Connecting to " + peripheral.getAddress() + " " + peripheral.getName());
        central.stopScan();
        setState(BT_CONNECTING);
        // Connect to device
        central.connectPeripheral(peripheral, protocol);
        // TODO: Log event
    }

    private void setState(int state) {
        Log.d(TAG, "BLE bluetooth state: " + BT_STATES[bluetoothState] + " -> " + BT_STATES[state]);
        bluetoothState = state;
        EventBus.getDefault().post(new BluetoothEvent());
    }

    /**
     * Remove the Quest's bond with every FlySight, after clearing the GATT cache of the
     * connected one. Needed after reflashing firmware with a different GATT table.
     * Caller should restart bluetooth afterwards; the FlySight must then be re-paired
     * (double-tap the button while the app is running).
     * @return number of bonds removed
     */
    public int forgetFlysights() {
        if (central == null) {
            Log.w(TAG, "forgetFlysights: BLE not started");
            return 0;
        }
        if (currentPeripheral != null) {
            boolean cleared = currentPeripheral.clearServicesCache();
            Log.i(TAG, "Cleared GATT cache for " + currentPeripheral.getAddress() + " ok=" + cleared);
        }
        int removed = 0;
        try {
            final BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null && adapter.getBondedDevices() != null) {
                for (BluetoothDevice device : adapter.getBondedDevices()) {
                    final String name = device.getName();
                    if (Flysight2Protocol.isFlysightName(name)) {
                        boolean ok = central.removeBond(device.getAddress());
                        Log.i(TAG, "removeBond " + name + " " + device.getAddress() + " ok=" + ok);
                        if (ok) removed++;
                    }
                }
            }
        } catch (SecurityException e) {
            Log.e(TAG, "Permission exception while removing bonds", e);
            Exceptions.report(e);
        }
        return removed;
    }

    public void stop() {
        // Stop scanning
        if (bluetoothState == BT_SCANNING) {
            central.stopScan();
        }
        setState(BT_STOPPING);
        if (currentPeripheral != null) {
            // Central cancel does more checks
            if (central != null) {
                central.cancelConnection(currentPeripheral);
            } else {
                currentPeripheral.cancelConnection();
            }
        }
        // Don't close central because it won't come back if we re-start
//        central.close();
        activity = null;
        setState(BT_STOPPED);
    }
}
