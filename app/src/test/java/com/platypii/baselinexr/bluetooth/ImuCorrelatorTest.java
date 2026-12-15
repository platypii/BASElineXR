package com.platypii.baselinexr.bluetooth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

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
