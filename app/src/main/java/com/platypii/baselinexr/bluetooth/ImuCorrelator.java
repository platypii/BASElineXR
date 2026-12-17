package com.platypii.baselinexr.bluetooth;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.platypii.baselinexr.measurements.MImuData;
import com.platypii.baselinexr.measurements.MTimeSync;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Simple IMU data combiner.
 * 
 * FlySight 2 sends accel and gyro as separate BLE packets.
 * We store the latest accel data and combine with gyro when it arrives
 * to produce a unified MImuData. No timestamp correlation - just use latest values.
 * The latest attitude (SD_ATT_Measurement, converted NWU -> ENU) is attached
 * to each IMU sample when it is recent enough. Firmware without that characteristic
 * (developfusion) still sends an ENU quaternion inside the gyro packet, used as a fallback.
 */
public class ImuCorrelator {
    private static final String TAG = "ImuCorrelator";
    
    // Latest accelerometer data
    private float latestAx = 0;
    private float latestAy = 0;
    private float latestAz = 0;
    private float latestAccelTemp = Float.NaN;
    private boolean hasAccel = false;

    // Latest attitude from SD_ATT_Measurement, already converted to ENU
    // Attitude older than this (in sensor time) is not attached to IMU samples,
    // e.g. after fusion is disabled and attitude packets stop
    private static final long ATTITUDE_MAX_AGE_MS = 1000;
    private float latestQw = Float.NaN;
    private float latestQx = Float.NaN;
    private float latestQy = Float.NaN;
    private float latestQz = Float.NaN;
    private long latestAttTimeMs = -1;
    private boolean hasAttitude = false;
    
    /**
     * Process accelerometer BLE packet. Stores latest values for next gyro packet.
     * 
     * @param value Raw BLE characteristic value
     */
    public void onAccelReceived(@NonNull byte[] value) {
        if (value.length < 1) {
            android.util.Log.w(TAG, "onAccelReceived: empty packet");
            return;
        }
        
        ByteBuffer buf = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN);
        int mask = buf.get() & 0xFF;
        
        // Skip timestamp if present
        if ((mask & 0x80) != 0) {
            buf.getInt();
        }
        
        // Parse accelerometer data (if present)
        if ((mask & 0x40) != 0) {
            latestAx = buf.getInt() / 100000f;  // g × 100000 -> g
            latestAy = buf.getInt() / 100000f;
            latestAz = buf.getInt() / 100000f;
            hasAccel = true;
        }
        
        // Parse temperature (if present)
        if ((mask & 0x20) != 0) {
            latestAccelTemp = buf.getShort() / 100f;  // 0.01°C -> °C
        }
    }
    
    /**
     * Process gyroscope BLE packet. Combines with latest accel to produce MImuData.
     * 
     * @param value Raw BLE characteristic value
     * @param timeSync Time synchronization (nullable if not yet synced)
     * @return Combined MImuData, or null if no accel data available yet
     */
    @Nullable
    public MImuData onGyroReceived(@NonNull byte[] value, @Nullable MTimeSync timeSync) {
        if (value.length < 1) {
            android.util.Log.w(TAG, "onGyroReceived: empty packet");
            return null;
        }
        
        ByteBuffer buf = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN);
        int mask = buf.get() & 0xFF;
        
        // Parse timestamp
        long sensorTimeMs = 0;
        final boolean gyroHasTime = (mask & 0x80) != 0;
        if (gyroHasTime) {
            sensorTimeMs = Integer.toUnsignedLong(buf.getInt());
        }
        
        // Parse gyroscope data (if present)
        float wx = 0, wy = 0, wz = 0;
        if ((mask & 0x40) != 0) {
            wx = buf.getInt() / 1000f;  // deg/s × 1000 -> deg/s
            wy = buf.getInt() / 1000f;
            wz = buf.getInt() / 1000f;
        }
        
        // Parse temperature (if present)
        float gyroTemp = Float.NaN;
        if ((mask & 0x20) != 0) {
            gyroTemp = buf.getShort() / 100f;  // 0.01°C -> °C
        }
        // Bit 0x10: legacy in-packet quaternion (developfusion/MotionFX firmware), body -> ENU, ×10000.
        // ESKF firmware never sets it and sends attitude on SD_ATT_Measurement instead.
        float gyroQw = Float.NaN, gyroQx = Float.NaN, gyroQy = Float.NaN, gyroQz = Float.NaN;
        if ((mask & 0x10) != 0 && buf.remaining() >= 8) {
            gyroQw = buf.getShort() / 10000f;
            gyroQx = buf.getShort() / 10000f;
            gyroQy = buf.getShort() / 10000f;
            gyroQz = buf.getShort() / 10000f;
        }

        if (!hasAccel) {
            android.util.Log.w(TAG, "onGyroReceived: no accel data yet");
            return null;
        }
        
        // Use accel temperature if gyro temperature not available
        float temperature = Float.isNaN(gyroTemp) ? latestAccelTemp : gyroTemp;
        
        // Convert sensor time to GPS millis
        double sensorTimeSec = sensorTimeMs / 1000.0;

        // Prefer the latest SD_ATT_Measurement attitude unless it is stale relative to this
        // gyro sample; otherwise fall back to the legacy in-packet quaternion (if any)
        float qw = gyroQw, qx = gyroQx, qy = gyroQy, qz = gyroQz;
        final boolean useEskfAttitude = hasAttitude && (latestAttTimeMs < 0 || !gyroHasTime
                || Math.abs(sensorTimeMs - latestAttTimeMs) <= ATTITUDE_MAX_AGE_MS);
        if (useEskfAttitude) {
            qw = latestQw;
            qx = latestQx;
            qy = latestQy;
            qz = latestQz;
        }

        // Create combined IMU data with quaternion
        return MImuData.fromSensorTimeWithQuat(sensorTimeSec, timeSync,
                wx, wy, wz, latestAx, latestAy, latestAz, temperature,
                qw, qx, qy, qz, useEskfAttitude);
    }

    /**
     * Process attitude BLE packet (SD_ATT_Measurement).
     * Format: [mask] [time u32 if 0x80] [qw,qx,qy,qz int16 ×10000 if 0x40]
     * The device quaternion maps body -> NWU; it is stored converted to ENU (body -> ENU),
     * which is the frame the rest of the app expects in MImuData.
     */
    public void onAttitudeReceived(@NonNull byte[] value) {
        if (value.length < 1) {
            android.util.Log.w(TAG, "onAttitudeReceived: empty packet");
            return;
        }

        ByteBuffer buf = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN);
        int mask = buf.get() & 0xFF;

        long attTimeMs = -1;
        if ((mask & 0x80) != 0) {
            if (buf.remaining() < 4) return;
            attTimeMs = Integer.toUnsignedLong(buf.getInt());
        }

        if ((mask & 0x40) != 0) {
            if (buf.remaining() < 8) return;
            final float[] enu = attitudeNwuToEnu(buf.getShort(), buf.getShort(), buf.getShort(), buf.getShort());
            if (enu == null) return;
            latestQw = enu[0];
            latestQx = enu[1];
            latestQy = enu[2];
            latestQz = enu[3];
            latestAttTimeMs = attTimeMs;
            hasAttitude = true;
        }
    }

    /**
     * Decode a FlySight attitude quaternion (int16 × 10000, body -> NWU), normalize it,
     * and convert it to body -> ENU: q_enu = (√½, 0, 0, √½) ⊗ q_nwu.
     * Returns {w, x, y, z} with w >= 0, or null if the quaternion is degenerate.
     */
    @Nullable
    static float[] attitudeNwuToEnu(short rawW, short rawX, short rawY, short rawZ) {
        double w = rawW, x = rawX, y = rawY, z = rawZ;
        final double norm = Math.sqrt(w * w + x * x + y * y + z * z);
        if (norm < 1e-6) return null;
        w /= norm;
        x /= norm;
        y /= norm;
        z /= norm;

        final double c = Math.sqrt(0.5);
        double ew = c * (w - z);
        double ex = c * (x - y);
        double ey = c * (y + x);
        double ez = c * (z + w);
        if (ew < 0) {
            ew = -ew;
            ex = -ex;
            ey = -ey;
            ez = -ez;
        }
        return new float[]{(float) ew, (float) ex, (float) ey, (float) ez};
    }

    /**
     * Clear stored data (e.g., on disconnect)
     */
    public void clear() {
        hasAccel = false;
        latestAx = latestAy = latestAz = 0;
        latestAccelTemp = Float.NaN;
        hasAttitude = false;
        latestAttTimeMs = -1;
    }
}
