package com.platypii.baselinexr.bluetooth;

import com.platypii.baselinexr.events.FlysightModeEvent;
import com.platypii.baselinexr.location.LocationCheck;
import com.platypii.baselinexr.location.NMEAException;
import com.platypii.baselinexr.measurements.MBaroData;
import com.platypii.baselinexr.measurements.MHumData;
import com.platypii.baselinexr.measurements.MImuData;
import com.platypii.baselinexr.measurements.MLocation;
import com.platypii.baselinexr.measurements.MMagData;
import com.platypii.baselinexr.measurements.MTimeSync;
import com.platypii.baselinexr.util.Exceptions;
import com.platypii.baselinexr.util.PubSub;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.le.ScanRecord;
import android.os.ParcelUuid;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.welie.blessed.BluetoothPeripheral;
import com.welie.blessed.BondState;
import com.welie.blessed.GattStatus;
import com.welie.blessed.WriteType;
import org.greenrobot.eventbus.EventBus;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public class Flysight2Protocol extends BleProtocol {
    private static final String TAG = "FlysightProtocol";
    
    // PubSub channels for sensor updates
    private final PubSub<MLocation> locationUpdates;
    public final PubSub<MImuData> imuUpdates = new PubSub<>();
    public final PubSub<MMagData> magUpdates = new PubSub<>();
    public final PubSub<MBaroData> baroUpdates = new PubSub<>();
    public final PubSub<MHumData> humUpdates = new PubSub<>();
    
    // IMU correlator for combining accel + gyro packets
    private final ImuCorrelator imuCorrelator = new ImuCorrelator();
    
    // Control point manager for sending commands
    public final Flysight2ControlPoint controlPoint = new Flysight2ControlPoint();
    
    // Track device mode (SLEEP=0, ACTIVE=1, etc.)
    private int deviceMode = FlysightModeEvent.MODE_SLEEP;
    private boolean sensorsSubscribed = false;
    
    // Time sync (TODO: implement proper TIME sync from FlySight)
    @Nullable
    private MTimeSync timeSync = null;
    
    // Bluetooth preferences for device pinning
    @NonNull
    private final BluetoothPreferences bluetoothPreferences;
    
    // Context for saving preferences (set after start)
    @Nullable
    private android.content.Context context = null;
    
    // Track if we've pinned the MAC for this connection
    private boolean macPinned = false;

    // True when connecting to a FlySight in pairing request mode, which must be bonded first
    private volatile boolean pairingConnection = false;

    // Flysight services
    private static final UUID flysightService0 = UUID.fromString("00000000-cc7a-482a-984a-7f2ed5b3e58f"); // File Transfer
    private static final UUID flysightService1 = UUID.fromString("00000001-cc7a-482a-984a-7f2ed5b3e58f"); // Sensor Data
    private static final UUID flysightService3 = UUID.fromString("00000003-cc7a-482a-984a-7f2ed5b3e58f"); // Device State

    // Flysight characteristics - File Transfer
    private static final UUID flysightCharacteristicRX = UUID.fromString("00000002-8e22-4541-9d4c-21edae82ed19");

    // Flysight characteristics - Sensor Data
    private static final UUID flysightCharacteristicGNSS = UUID.fromString("00000000-8e22-4541-9d4c-21edae82ed19");
    private static final UUID flysightCharacteristicControlPoint = UUID.fromString("00000006-8e22-4541-9d4c-21edae82ed19");
    private static final UUID flysightCharacteristicBaro = UUID.fromString("00000008-8e22-4541-9d4c-21edae82ed19");
    private static final UUID flysightCharacteristicAccel = UUID.fromString("00000009-8e22-4541-9d4c-21edae82ed19");
    private static final UUID flysightCharacteristicGyro = UUID.fromString("0000000A-8e22-4541-9d4c-21edae82ed19");
    private static final UUID flysightCharacteristicMag = UUID.fromString("0000000B-8e22-4541-9d4c-21edae82ed19");
    private static final UUID flysightCharacteristicHum = UUID.fromString("0000000C-8e22-4541-9d4c-21edae82ed19");
    private static final UUID flysightCharacteristicAtt = UUID.fromString("0000000D-8e22-4541-9d4c-21edae82ed19");

    // Flysight characteristics - Device State
    private static final UUID flysightCharacteristicMode = UUID.fromString("00000005-8e22-4541-9d4c-21edae82ed19");
    private static final UUID flysightCharacteristicDeviceControlPoint = UUID.fromString("00000007-8e22-4541-9d4c-21edae82ed19");

    // Flysight commands
    private static final byte[] flysightCommandHeartbeat = new byte[]{(byte) 0xfe};

    private static final long gpsEpochMilliseconds = 315964800000L - 18000L; // January 6, 1980 - 18s
    private static final long millisecondsPerWeek = 604800000L;

    // Bionic Avionics manufacturer ID for FlySight
    private static final int MANUFACTURER_ID_BIONIC = 0x09DB;

    public Flysight2Protocol(@NonNull PubSub<MLocation> locationUpdates, @NonNull BluetoothPreferences bluetoothPreferences) {
        this.locationUpdates = locationUpdates;
        this.bluetoothPreferences = bluetoothPreferences;
    }
    
    /**
     * Set context for saving preferences. Call after starting the service.
     */
    public void setContext(@NonNull android.content.Context context) {
        this.context = context;
    }
    
    /**
     * Pin the currently connected FlySight device by MAC address and name.
     * Called automatically after receiving valid data from a connection.
     */
    private void pinDeviceIfNeeded(@NonNull BluetoothPeripheral peripheral) {
        if (macPinned || context == null) {
            return;
        }
        String address = peripheral.getAddress();
        String name = peripheral.getName();
        
        // Only pin if not already pinned or if this is the pinned device
        if (bluetoothPreferences.flysightPinnedMac == null || 
            bluetoothPreferences.flysightPinnedMac.equals(address)) {
            bluetoothPreferences.pinFlysightDevice(context, address, name);
            macPinned = true;
            Log.i(TAG, "Pinned FlySight device: " + name + " " + address);
        }
    }

    @Override
    public boolean canParse(@NonNull BluetoothPeripheral peripheral, @Nullable ScanRecord record) {
        String name = peripheral.getName();
        String address = peripheral.getAddress();
        
        // First check if this is a FlySight device by name
        // Accept "KFS" or "FlySightDev" (dev device with renamed name to avoid conflicts)
        if (!isFlysightName(name)) {
            return false;
        }
        
        // Check if device advertises the Sensor Data service UUID (optional - may not be in every packet)
        boolean hasServiceUuid = false;
        if (record != null) {
            final List<ParcelUuid> services = record.getServiceUuids();
            if (services != null) {
                for (ParcelUuid parcelUuid : services) {
                    if (parcelUuid.getUuid().equals(flysightService1)) {
                        hasServiceUuid = true;
                        Log.i(TAG, "FlySight " + address + " advertises Sensor Data service UUID");
                        break;
                    }
                }
            }
        }
        
        // Check manufacturer data to ensure we're not connecting to a device in pairing mode
        // FlySight uses manufacturer data with status byte: 0x00 = normal, 0x01 = pairing mode
        if (record != null) {
            byte[] mfgData = record.getManufacturerSpecificData(MANUFACTURER_ID_BIONIC);
            if (mfgData != null && mfgData.length >= 1) {
                int statusByte = mfgData[0] & 0xFF;
                if (statusByte == 0x01) {
                    // Pairing request mode: only connect (and bond) if the Quest has no bonded FlySight,
                    // otherwise skip it to avoid pairing popups from other devices
                    if (hasBondedFlysight()) {
                        Log.w(TAG, "Skipping FlySight " + address + " - device is in pairing mode (status=0x01)");
                        return false;
                    }
                    Log.i(TAG, "FlySight " + address + " is in pairing mode and no FlySight is bonded, connecting to pair");
                    pairingConnection = true;
                    return true;
                }
                if (!hasBondedFlysight()) {
                    // Not bonded and not in pairing mode: the FlySight would reject the encrypted link
                    Log.d(TAG, "Skipping FlySight " + address + " - not bonded; double-tap the button to pair");
                    return false;
                }
                Log.i(TAG, "Found FlySight device! " + name + " " + address + " (status=0x" + String.format("%02X", statusByte) + ", svcUuid=" + hasServiceUuid + ")");
            } else {
                Log.i(TAG, "Found FlySight device! " + name + " " + address + " (no mfg data, svcUuid=" + hasServiceUuid + ")");
            }
        } else {
            Log.i(TAG, "Found FlySight device! " + name + " " + address + " (no scan record)");
        }
        
        pairingConnection = false;
        return true;
    }

    /**
     * True if the Quest already has a bonded FlySight. Unknown (no permission) counts as bonded,
     * so we never connect to pairing-mode devices unexpectedly.
     */
    private boolean hasBondedFlysight() {
        try {
            final BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return true;
            final Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null) return true;
            for (BluetoothDevice device : bonded) {
                if (isFlysightName(device.getName())) {
                    return true;
                }
            }
            return false;
        } catch (SecurityException e) {
            Log.w(TAG, "Cannot read bonded devices", e);
            return true;
        }
    }

    /** FlySight advertising names: "KFS", or "FlySightDev" for the renamed dev unit. */
    static boolean isFlysightName(@Nullable String name) {
        return "KFS".equals(name) || "FlySightDev".equals(name);
    }

    @Override
    public void onServicesDiscovered(@NonNull BluetoothPeripheral peripheral) {
        Log.i(TAG, "flysight services discovered " + peripheral.getCurrentMtu());
        
        // CRITICAL: Verify the FlySight 2 Sensor Data service exists with the correct UUID
        // This prevents connecting to other devices named "FlySight" (e.g., FlySight 1)
        boolean hasFlysightSensorService = false;
        boolean hasFlysightStateService = false;
        
        // Enumerate all services and characteristics for debugging
        int sensorDataCharCount = 0;
        for (android.bluetooth.BluetoothGattService service : peripheral.getServices()) {
            UUID serviceUuid = service.getUuid();
            String serviceUuidStr = serviceUuid.toString();
            Log.d(TAG, "  Service: " + serviceUuidStr.substring(0, 8) + "...");
            
            // Check for FlySight 2 specific services (full UUID match)
            if (serviceUuid.equals(flysightService1)) {
                hasFlysightSensorService = true;
                Log.i(TAG, "  -> FlySight 2 Sensor Data service FOUND");
            }
            if (serviceUuid.equals(flysightService3)) {
                hasFlysightStateService = true;
                Log.i(TAG, "  -> FlySight 2 Device State service FOUND");
            }
            
            for (android.bluetooth.BluetoothGattCharacteristic c : service.getCharacteristics()) {
                String charUuid = c.getUuid().toString();
                int props = c.getProperties();
                String propsStr = "";
                if ((props & 0x01) != 0) propsStr += "BROADCAST ";
                if ((props & 0x02) != 0) propsStr += "READ ";
                if ((props & 0x04) != 0) propsStr += "WRITE_NO_RSP ";
                if ((props & 0x08) != 0) propsStr += "WRITE ";
                if ((props & 0x10) != 0) propsStr += "NOTIFY ";
                if ((props & 0x20) != 0) propsStr += "INDICATE ";
                Log.d(TAG, "    Char: " + charUuid.substring(0, 8) + "... props=" + propsStr);
                
                // Count Sensor Data service characteristics (full UUID match)
                if (serviceUuid.equals(flysightService1)) {
                    sensorDataCharCount++;
                }
            }
        }
        
        Log.i(TAG, "Sensor Data service has " + sensorDataCharCount + " characteristics");
        
        // Verify the FlySight 2 services exist
        if (!hasFlysightSensorService || !hasFlysightStateService) {
            Log.w(TAG, "Warning: Device missing expected FlySight 2 services");
            Log.w(TAG, "  hasFlysightSensorService=" + hasFlysightSensorService + " hasFlysightStateService=" + hasFlysightStateService);
            // Continue anyway - firmware variations may have different service layouts
        }
        
        if (pairingConnection && peripheral.getBondState() != BondState.BONDED) {
            // Connected to a FlySight in pairing mode: bond first, then continue in onBondingSucceeded
            if (peripheral.getBondState() == BondState.BONDING) {
                Log.i(TAG, "Bonding already in progress with " + peripheral.getAddress());
            } else {
                boolean ok = peripheral.createBond();
                Log.i(TAG, "createBond " + peripheral.getAddress() + " ok=" + ok);
            }
            return;
        }
        pairingConnection = false;
        startSession(peripheral);
    }

    private void startSession(@NonNull BluetoothPeripheral peripheral) {
        peripheral.requestMtu(256);
        // Heartbeat keeps connection alive by resetting the 30s BLE idle timeout
        // This is needed when no sensor data is flowing (custom firmware may not stream)
        startHeartbeat(peripheral, flysightService0, flysightCharacteristicRX);
    }

    @Override
    public void onBondingStarted(@NonNull BluetoothPeripheral peripheral) {
        Log.i(TAG, "Bonding started with " + peripheral.getAddress());
    }

    @Override
    public void onBondingSucceeded(@NonNull BluetoothPeripheral peripheral) {
        Log.i(TAG, "Bonding succeeded with " + peripheral.getAddress() + " " + peripheral.getName());
        if (pairingConnection) {
            pairingConnection = false;
            startSession(peripheral);
        }
    }

    @Override
    public void onBondingFailed(@NonNull BluetoothPeripheral peripheral) {
        Log.e(TAG, "Bonding failed with " + peripheral.getAddress() + ", disconnecting");
        pairingConnection = false;
        peripheral.cancelConnection();
    }

    // Track which peripheral we're connected to for delayed commands
    private BluetoothPeripheral connectedPeripheral = null;
    
    @Override
    public void onMtuChanged(@NonNull BluetoothPeripheral peripheral, int mtu, @NonNull GattStatus status) {
        Log.i(TAG, "flysight mtu changed " + mtu + " status=" + status);
        connectedPeripheral = peripheral;
        controlPoint.setPeripheral(peripheral);
        sensorsSubscribed = false;
        
        // Subscribe to Control Point (SD_Control_Point) for command responses
        boolean cpOk = peripheral.setNotify(flysightService1, flysightCharacteristicControlPoint, true);
        Log.i(TAG, "setNotify SD control point=" + cpOk);
        
        // Subscribe to DS_Control_Point for firmware version/device ID commands
        // Re-enabled after improving device filtering (service UUID + MAC pinning)
        boolean dsCpOk = peripheral.setNotify(flysightService3, flysightCharacteristicDeviceControlPoint, true);
        Log.i(TAG, "setNotify DS control point=" + dsCpOk);
        
        // Subscribe to Device Mode (DS_Mode) to detect ACTIVE mode transitions
        boolean modeOk = peripheral.setNotify(flysightService3, flysightCharacteristicMode, true);
        Log.i(TAG, "setNotify device mode=" + modeOk);
        
        // Also read current mode immediately
        peripheral.readCharacteristic(flysightService3, flysightCharacteristicMode);
    }
    
    private void subscribeToSensors(@NonNull BluetoothPeripheral peripheral) {
        // Subscribe to all sensor characteristics
        boolean gnssOk = peripheral.setNotify(flysightService1, flysightCharacteristicGNSS, true);
        boolean accelOk = peripheral.setNotify(flysightService1, flysightCharacteristicAccel, true);
        boolean gyroOk = peripheral.setNotify(flysightService1, flysightCharacteristicGyro, true);
        boolean magOk = peripheral.setNotify(flysightService1, flysightCharacteristicMag, true);
        boolean baroOk = peripheral.setNotify(flysightService1, flysightCharacteristicBaro, true);
        boolean humOk = peripheral.setNotify(flysightService1, flysightCharacteristicHum, true);
        // Attitude only streams with Enable_Fusion=1; missing on older firmware
        boolean attOk = peripheral.setNotify(flysightService1, flysightCharacteristicAtt, true);
        Log.i(TAG, "setNotify results: gnss=" + gnssOk + " accel=" + accelOk + " gyro=" + gyroOk + " mag=" + magOk + " baro=" + baroOk + " hum=" + humOk + " att=" + attOk);
    }

    @Override
    public void onNotificationStateUpdate(@NonNull BluetoothPeripheral peripheral,
            @NonNull BluetoothGattCharacteristic characteristic, @NonNull GattStatus status) {
        String uuidShort = characteristic.getUuid().toString().substring(0, 8);
        Log.i(TAG, "onNotificationStateUpdate: uuid=" + uuidShort + " status=" + status);
        
        // Control point ready - we can now send commands
        if (characteristic.getUuid().equals(flysightCharacteristicControlPoint) && status == GattStatus.SUCCESS) {
            Log.i(TAG, "Control point ready for commands");
            // Subscribe to sensors immediately - custom firmware may always report SLEEP
            // even when active and streaming data
            if (!sensorsSubscribed) {
                onDeviceBecameActive(peripheral);
            }
        }
        
        // Device mode subscription ready
        if (characteristic.getUuid().equals(flysightCharacteristicMode) && status == GattStatus.SUCCESS) {
            Log.i(TAG, "Device mode notifications enabled");
        }
    }

    @Override
    public void onCharacteristicUpdate(@NonNull BluetoothPeripheral peripheral, @NonNull byte[] value, 
            @NonNull BluetoothGattCharacteristic characteristic, @NonNull GattStatus status) {
        if (status != GattStatus.SUCCESS || value.length == 0) {
            Log.w(TAG, "onCharacteristicUpdate: status=" + status + " len=" + value.length);
            return;
        }
        
        // Note: Pinning disabled - we now rely solely on service UUID for device identification
        // pinDeviceIfNeeded(peripheral);
        
        // Route by characteristic UUID
        UUID uuid = characteristic.getUuid();
        // Log characteristic UUID (abbreviated) for debugging
        String uuidShort = uuid.toString().substring(0, 8);
        Log.v(TAG, "onCharacteristicUpdate: uuid=" + uuidShort + " len=" + value.length);
        try {
            if (uuid.equals(flysightCharacteristicGNSS)) {
                processGnss(value);
            } else if (uuid.equals(flysightCharacteristicAccel)) {
                processAccel(value);
            } else if (uuid.equals(flysightCharacteristicGyro)) {
                processGyro(value);
            } else if (uuid.equals(flysightCharacteristicMag)) {
                processMag(value);
            } else if (uuid.equals(flysightCharacteristicBaro)) {
                processBaro(value);
            } else if (uuid.equals(flysightCharacteristicHum)) {
                processHum(value);
            } else if (uuid.equals(flysightCharacteristicAtt)) {
                imuCorrelator.onAttitudeReceived(value);
            } else if (uuid.equals(flysightCharacteristicControlPoint)) {
                controlPoint.processResponse(value);
            } else if (uuid.equals(flysightCharacteristicDeviceControlPoint)) {
                controlPoint.processResponse(value);
            } else if (uuid.equals(flysightCharacteristicMode)) {
                processDsMode(value);
            } else {
                // Unknown characteristic, use legacy processBytes
                processBytes(peripheral, value);
            }
        } catch (Exception e) {
            Exceptions.report(e);
        }
    }
    
    /**
     * Handle DS_Mode characteristic update (device mode changes)
     * Mode values: 0=SLEEP, 1=ACTIVE, 2=CONFIG, 3=USB, 4=PAIRING, 5=START
     */
    private void processDsMode(@NonNull byte[] value) {
        if (value.length < 1) {
            Log.w(TAG, "DS_Mode value too short");
            return;
        }
        int previousMode = deviceMode;
        deviceMode = value[0] & 0xFF;
        Log.i(TAG, "Device mode: " + FlysightModeEvent.modeName(previousMode) + " -> " + FlysightModeEvent.modeName(deviceMode));
        
        // Post event for other components
        EventBus.getDefault().post(new FlysightModeEvent(deviceMode, previousMode));
        
        // If transitioning to ACTIVE mode, configure and subscribe to sensors
        if ((deviceMode == FlysightModeEvent.MODE_ACTIVE || deviceMode == FlysightModeEvent.MODE_START) 
                && !sensorsSubscribed && connectedPeripheral != null) {
            onDeviceBecameActive(connectedPeripheral);
        }
    }
    
    /**
     * Request a read of the current device mode.
     * The result will be delivered via processDsMode() and posted as FlysightModeEvent.
     */
    public void requestModeRead() {
        controlPoint.readMode();
    }
    
    /**
     * Called when device enters ACTIVE mode - subscribe to sensor data streams.
     * Note: Divider configuration is NOT done automatically. Production devices use config.txt.
     * For dev devices, call configureSensorDividers() manually or through UI.
     */
    private void onDeviceBecameActive(@NonNull BluetoothPeripheral peripheral) {
        Log.i(TAG, "Device became active, subscribing to sensors...");
        
        // Note: Divider configuration removed from automatic flow.
        // Production devices have dividers set from config.txt.
        // Dev devices can call controlPoint.configureAllDividers() manually.
        
        // Subscribe to sensor data
        subscribeToSensors(peripheral);
        sensorsSubscribed = true;
    }

    @Override
    public void processBytes(@NonNull BluetoothPeripheral peripheral, @NonNull byte[] value) {
        // Legacy fallback - try to parse as GNSS
        processGnss(value);
    }

    /**
     * Parse GNSS measurement from SD_GNSS_Measurement characteristic
     */
    private void processGnss(@NonNull byte[] value) {
        try {
            // FlySight2 RC pre-2024-11-11 didn't have flag byte
            if (value.length == 29 && value[0] == -80) { // 0xb0
                value = Arrays.copyOfRange(value, 1, value.length);
            }
            final ByteBuffer buf = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN);
            final int tow = buf.getInt(0); // gps time of week
            final double lng = buf.getInt(4) * 1e-7;
            final double lat = buf.getInt(8) * 1e-7;
            final double alt = buf.getInt(12) * 1e-3;
            final double vN = buf.getInt(16) * 1e-3;
            final double vE = buf.getInt(20) * 1e-3;
            final double climb = buf.getInt(24) * -1e-3;

            // Calculate gps week from current system time
            final long now = System.currentTimeMillis();
            final long gpsTime = now - gpsEpochMilliseconds;
            final long gpsWeek = gpsTime / millisecondsPerWeek;
            // TODO: Check if near the start or end of the week
            // Calculate epoch time from time-of-week
            final long millis = gpsWeek * millisecondsPerWeek + tow + gpsEpochMilliseconds;

            final int locationError = LocationCheck.validate(lat, lng);
            if (locationError == LocationCheck.VALID) {
                final MLocation loc = new MLocation(
                        millis, lat, lng, alt, climb, vN, vE,
                        Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, -1
                );
                Log.d(TAG, "flysight -> app: gps " + loc);
                // Update listeners
                locationUpdates.post(loc);
            } else {
                Log.w(TAG, LocationCheck.message[locationError] + ": " + lat + "," + lng);
                Exceptions.report(new NMEAException(LocationCheck.message[locationError] + ": " + lat + "," + lng));
            }
        } catch (Exception e) {
            Exceptions.report(e);
        }
    }

    /**
     * Parse accelerometer measurement from SD_ACCEL_Measurement characteristic
     * Buffers data until matching gyro arrives (via ImuCorrelator)
     */
    private void processAccel(@NonNull byte[] value) {
        imuCorrelator.onAccelReceived(value);
    }

    /**
     * Parse gyroscope measurement from SD_GYRO_Measurement characteristic
     * Combines with buffered accel data to emit MImuData
     */
    private void processGyro(@NonNull byte[] value) {
        MImuData imu = imuCorrelator.onGyroReceived(value, timeSync);
        if (imu != null) {
            imuUpdates.post(imu);
        } else {
            Log.w(TAG, "flysight gyro: no matching accel found");
        }
    }

    /**
     * Parse magnetometer measurement from SD_MAG_Measurement characteristic
     * Format: [mask] [time?] [x,y,z?] [temp?]
     */
    private void processMag(@NonNull byte[] value) {
        if (value.length < 1) return;
        
        ByteBuffer buf = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN);
        int mask = buf.get() & 0xFF;
        
        // Parse timestamp
        long sensorTimeMs = 0;
        if ((mask & 0x80) != 0) {
            sensorTimeMs = Integer.toUnsignedLong(buf.getInt());
        }
        
        // Parse magnetometer data (mGauss -> Gauss)
        float magX = 0, magY = 0, magZ = 0;
        if ((mask & 0x40) != 0) {
            magX = buf.getShort() / 1000f;  // mGauss -> Gauss
            magY = buf.getShort() / 1000f;
            magZ = buf.getShort() / 1000f;
        }
        
        // Parse temperature
        float temperature = Float.NaN;
        if ((mask & 0x20) != 0) {
            temperature = buf.getShort() / 100f;  // 0.01°C -> °C
        }
        
        double sensorTimeSec = sensorTimeMs / 1000.0;
        MMagData mag = MMagData.fromSensorTime(sensorTimeSec, timeSync, magX, magY, magZ, temperature);
        magUpdates.post(mag);
    }

    /**
     * Parse barometer measurement from SD_BARO_Measurement characteristic
     * Format: [mask] [time?] [pressure?] [temp?]
     */
    private void processBaro(@NonNull byte[] value) {
        if (value.length < 1) return;
        
        ByteBuffer buf = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN);
        int mask = buf.get() & 0xFF;
        
        // Parse timestamp
        long sensorTimeMs = 0;
        if ((mask & 0x80) != 0) {
            sensorTimeMs = Integer.toUnsignedLong(buf.getInt());
        }
        
        // Parse pressure (Pa)
        float pressure = 0;
        if ((mask & 0x40) != 0) {
            pressure = buf.getInt();  // Pa
        }
        
        // Parse temperature
        float temperature = Float.NaN;
        if ((mask & 0x20) != 0) {
            temperature = buf.getShort() / 100f;  // 0.01°C -> °C
        }
        
        double sensorTimeSec = sensorTimeMs / 1000.0;
        MBaroData baro = MBaroData.fromSensorTime(sensorTimeSec, timeSync, pressure, temperature);
        baroUpdates.post(baro);
    }

    /**
     * Parse humidity measurement from SD_HUM_Measurement characteristic
     * Format: [mask] [time?] [humidity?] [temp?]
     */
    private void processHum(@NonNull byte[] value) {
        if (value.length < 1) return;

        ByteBuffer buf = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN);
        int mask = buf.get() & 0xFF;

        // Parse timestamp
        long sensorTimeMs = 0;
        if ((mask & 0x80) != 0) {
            sensorTimeMs = Integer.toUnsignedLong(buf.getInt());
        }

        // Parse humidity (0.1% RH -> %)
        float humidity = 0;
        if ((mask & 0x40) != 0) {
            short rawHum = buf.getShort();
            humidity = (rawHum & 0xFFFF) / 10f;  // uint16, 0.1% -> %
        }

        // Parse temperature
        float temperature = Float.NaN;
        if ((mask & 0x20) != 0) {
            short rawTemp = buf.getShort();
            temperature = rawTemp / 100f;  // 0.01°C -> °C
        }

        double sensorTimeSec = sensorTimeMs / 1000.0;
        MHumData hum = MHumData.fromSensorTime(sensorTimeSec, timeSync, humidity, temperature);
        humUpdates.post(hum);
    }

    private void startHeartbeat(@NonNull BluetoothPeripheral peripheral, @NonNull UUID service, @NonNull UUID characteristic) {
        // Start heartbeat thread
        new Thread(() -> {
            try {
                while (true) {
                    // Send heartbeat every 14.5 seconds
                    if (peripheral.writeCharacteristic(service, characteristic, flysightCommandHeartbeat, WriteType.WITHOUT_RESPONSE)) {
                        Thread.sleep(14500);
                    } else {
                        Log.w(TAG, "Failed to send heartbeat, stopping heartbeat thread");
                        break;
                    }
                }
            } catch (InterruptedException e) {
                Log.i(TAG, "Heartbeat thread interrupted");
            }
        }).start();
    }
}
