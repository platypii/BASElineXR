package com.platypii.baselinexr.bluetooth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.meta.spatial.core.Quaternion;
import com.platypii.baselinexr.sensor.SensorMath;
import org.junit.Test;

public class ImuCorrelatorTest {
    private static final float EPS = 1e-4f;
    private static final short H = 7071; // √½ × 10000

    private static void assertQuat(float[] q, double w, double x, double y, double z) {
        assertEquals(w, q[0], EPS);
        assertEquals(x, q[1], EPS);
        assertEquals(y, q[2], EPS);
        assertEquals(z, q[3], EPS);
    }

    @Test
    public void flatLightEdgeNorthIsEnuIdentity() {
        // ble.md example: flat, face up, +y North -> q_nwu = (√½, 0, 0, −√½), identity in ENU
        assertQuat(ImuCorrelator.attitudeNwuToEnu(H, (short) 0, (short) 0, (short) -H), 1, 0, 0, 0);
    }

    @Test
    public void nwuIdentityIsPlus90YawInEnu() {
        // NWU identity: body x North, y West -> in ENU that's +90° about Up
        final double c = Math.sqrt(0.5);
        assertQuat(ImuCorrelator.attitudeNwuToEnu((short) 10000, (short) 0, (short) 0, (short) 0), c, 0, 0, c);
    }

    @Test
    public void bodyVectorsLandOnMatchingEnuAxes() {
        // 90° roll about NWU North: body x -> North, body y -> Up
        final float[] q = ImuCorrelator.attitudeNwuToEnu(H, H, (short) 0, (short) 0);
        final double[] x = rotate(q, 1, 0, 0);
        assertEquals(0, x[0], EPS);
        assertEquals(1, x[1], EPS); // ENU North
        assertEquals(0, x[2], EPS);
        final double[] y = rotate(q, 0, 1, 0);
        assertEquals(0, y[0], EPS);
        assertEquals(0, y[1], EPS);
        assertEquals(1, y[2], EPS); // ENU Up
    }

    @Test
    public void normalizesAndCanonicalizesSign() {
        // -q with a non-unit scale is the same attitude
        assertQuat(ImuCorrelator.attitudeNwuToEnu((short) -5000, (short) 0, (short) 0, (short) 5000), 1, 0, 0, 0);
    }

    @Test
    public void degenerateQuaternionIsRejected() {
        assertNull(ImuCorrelator.attitudeNwuToEnu((short) 0, (short) 0, (short) 0, (short) 0));
    }

    private static Quaternion halfTurnX(Quaternion q) {
        return new Quaternion(q.getW(), q.getX(), -q.getY(), -q.getZ());
    }

    /**
     * Bench-test model of the ESKF Meta-frame attitude: half-turn-about-X basis and a +90° nav yaw
     * relative to Quest tracking (seen as a steady +85° readout with matching motions).
     */
    @Test
    public void eskfRearMountStaysZeroForSeparatePitchYawAndRoll() {
        final float c = (float) Math.sqrt(0.5);
        final float w = (float) Math.cos(Math.PI / 12);
        final float s = (float) Math.sin(Math.PI / 12);
        final Quaternion metaToEnu = new Quaternion(c, c, 0f, 0f);
        final Quaternion navYaw = new Quaternion(c, 0f, c, 0f);
        final Quaternion northFacingHead = new Quaternion(0f, 0f, 1f, 0f);
        final Quaternion[] headMotions = {
                new Quaternion(1f, 0f, 0f, 0f), // level, facing North
                new Quaternion(w, s, 0f, 0f),   // pitch only
                new Quaternion(w, 0f, s, 0f),   // yaw only
                new Quaternion(w, 0f, 0f, s)    // roll only
        };
        for (Quaternion motion : headMotions) {
            final Quaternion head = motion.times(northFacingHead);
            final Quaternion measuredMeta = halfTurnX(navYaw.times(head.times(SensorMath.INSTANCE.getNominalRearMount())));
            final Quaternion enu = metaToEnu.times(measuredMeta);
            final Quaternion body = SensorMath.INSTANCE.enuAttitudeToTracking(enu, 0f, true);
            final SensorMath.MountAngles angles = SensorMath.INSTANCE.rearMountOffset(body, head);
            assertEquals(0.0, angles.getYaw(), 1e-2);
            assertEquals(0.0, angles.getPitch(), 1e-2);
            assertEquals(0.0, angles.getRoll(), 1e-2);

            final Quaternion motionFx = SensorMath.INSTANCE.enuAttitudeToTracking(enu, 0f, false);
            assertEquals(1f, Math.abs(motionFx.dot(measuredMeta)), EPS);
        }
    }

    @Test
    public void bodyLocalYawTrimWouldSwapPitchAndRoll() {
        // Regression for the bench report: a -90° trim on the sensor side turns head pitch into roll.
        final float c = (float) Math.sqrt(0.5);
        final float w = (float) Math.cos(Math.PI / 12);
        final float s = (float) Math.sin(Math.PI / 12);
        final Quaternion metaToEnu = new Quaternion(c, c, 0f, 0f);
        final Quaternion navYaw = new Quaternion(c, 0f, c, 0f);
        final Quaternion trim = new Quaternion(c, 0f, -c, 0f);
        final Quaternion head = new Quaternion(w, s, 0f, 0f).times(new Quaternion(0f, 0f, 1f, 0f));
        final Quaternion measuredMeta = halfTurnX(navYaw.times(head.times(SensorMath.INSTANCE.getNominalRearMount())));
        final Quaternion worldTrimmed = SensorMath.INSTANCE.enuAttitudeToTracking(metaToEnu.times(measuredMeta), 0f, true);
        final Quaternion localTrimmed = trim.inverse().times(worldTrimmed).times(trim);
        final SensorMath.MountAngles angles = SensorMath.INSTANCE.rearMountOffset(localTrimmed, head);
        assertTrue(Math.abs(angles.getPitch()) + Math.abs(angles.getRoll()) > 10.0);
    }

    @Test
    public void savedMountZeroesResidualForTiltedMountThroughHeadMotion() {
        final float w = (float) Math.cos(Math.PI / 12);
        final float s = (float) Math.sin(Math.PI / 12);
        final double half = Math.toRadians(20) / 2;
        // Sensor sits higher on the helmet: +20° pitch about head X, relative to the nominal rear mount.
        final Quaternion tilt = new Quaternion((float) Math.cos(half), (float) Math.sin(half), 0f, 0f);
        final Quaternion northFacingHead = new Quaternion(0f, 0f, 1f, 0f);
        final Quaternion body0 = northFacingHead.times(tilt).times(SensorMath.INSTANCE.getNominalRearMount());

        final Quaternion measured = SensorMath.INSTANCE.rearMountRotation(body0, northFacingHead);
        final SensorMath.MountAngles saved = SensorMath.INSTANCE.mountAngles(measured);
        assertEquals(0.0, saved.getYaw(), 1e-2);
        assertEquals(20.0, Math.abs(saved.getPitch()), 1e-2);
        assertEquals(0.0, saved.getRoll(), 1e-2);

        final Quaternion[] headMotions = {
                new Quaternion(w, s, 0f, 0f),
                new Quaternion(w, 0f, s, 0f),
                new Quaternion(w, 0f, 0f, s)
        };
        for (Quaternion motion : headMotions) {
            final Quaternion head = motion.times(northFacingHead);
            final Quaternion body = head.times(tilt).times(SensorMath.INSTANCE.getNominalRearMount());
            final SensorMath.MountAngles residual = SensorMath.INSTANCE.rearMountOffset(body, head, measured);
            assertEquals(0.0, residual.getYaw(), 1e-2);
            assertEquals(0.0, residual.getPitch(), 1e-2);
            assertEquals(0.0, residual.getRoll(), 1e-2);
        }
    }

    private static double[] rotate(float[] q, double vx, double vy, double vz) {
        final double w = q[0], x = q[1], y = q[2], z = q[3];
        final double tx = 2 * (y * vz - z * vy);
        final double ty = 2 * (z * vx - x * vz);
        final double tz = 2 * (x * vy - y * vx);
        return new double[]{
                vx + w * tx + (y * tz - z * ty),
                vy + w * ty + (z * tx - x * tz),
                vz + w * tz + (x * ty - y * tx)
        };
    }
}
