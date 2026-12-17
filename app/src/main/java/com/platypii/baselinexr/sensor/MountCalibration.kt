package com.platypii.baselinexr.sensor

import android.content.Context
import android.util.Log
import com.meta.spatial.core.Quaternion
import kotlin.math.sqrt

/**
 * Saved FlySight-to-headset mount, stored as a head-local rotation relative to the nominal
 * rear mount (identity = sensor sits square in the headset strap).
 */
object MountCalibration {
    private const val TAG = "MountCalibration"
    private const val PREF_NAME = "BASElineXRPrefs"
    private const val KEY_W = "mountOffsetQw"
    private const val KEY_X = "mountOffsetQx"
    private const val KEY_Y = "mountOffsetQy"
    private const val KEY_Z = "mountOffsetQz"

    @Volatile
    var mountOffset: Quaternion = Quaternion(w = 1f)
        private set

    val isDefault: Boolean
        get() = mountOffset.w >= 0.999999f

    fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val q = Quaternion(
            w = prefs.getFloat(KEY_W, 1f),
            x = prefs.getFloat(KEY_X, 0f),
            y = prefs.getFloat(KEY_Y, 0f),
            z = prefs.getFloat(KEY_Z, 0f)
        )
        mountOffset = normalized(q) ?: Quaternion(w = 1f)
        Log.i(TAG, "Loaded mount offset: ${SensorMath.mountAngles(mountOffset)}")
    }

    fun save(context: Context, offset: Quaternion) {
        val q = normalized(offset) ?: return
        mountOffset = q
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_W, q.w)
            .putFloat(KEY_X, q.x)
            .putFloat(KEY_Y, q.y)
            .putFloat(KEY_Z, q.z)
            .apply()
        Log.i(TAG, "Saved mount offset: ${SensorMath.mountAngles(q)}")
    }

    fun reset(context: Context) {
        mountOffset = Quaternion(w = 1f)
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .remove(KEY_W).remove(KEY_X).remove(KEY_Y).remove(KEY_Z)
            .apply()
        Log.i(TAG, "Reset mount offset to nominal rear mount")
    }

    private fun normalized(q: Quaternion): Quaternion? {
        val norm = sqrt(q.w * q.w + q.x * q.x + q.y * q.y + q.z * q.z)
        if (!norm.isFinite() || norm < 1e-6f) return null
        // Canonical w >= 0 so isDefault and stored values are unambiguous.
        val s = if (q.w < 0f) -norm else norm
        return Quaternion(w = q.w / s, x = q.x / s, y = q.y / s, z = q.z / s)
    }
}
