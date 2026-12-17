# FlySight 2 Coordinate Systems

This document describes the coordinate systems used by the FlySight 2 sensor fusion and how orientation data is interpreted in BASElineXR.

## ENU World Frame

`developfusion` sends a body → **ENU (East-North-Up)** MotionFX quaternion in the gyro packet. `developESKF` sends body → **NWU (North-West-Up)** on `SD_ATT_Measurement` (`0000000D-...`, see [ble.md](../ble.md)). `ImuCorrelator` converts the latter once with `q_enu = (√½, 0, 0, √½) ⊗ q_nwu`, so both sources reach the renderer in ENU. At ENU identity `(1, 0, 0, 0)`, the device is flat with its front edge pointing North.

With ESKF, heading is relative (arbitrary yaw, slow drift) until it aligns from GNSS, at which point yaw steps once to true heading. The ESKF does not use a magnetometer.

- **+X** → East
- **+Y** → North  
- **+Z** → Up (opposite to gravity)

## Device Axes at Identity Quaternion

When the FlySight 2 reports identity quaternion `(1, 0, 0, 0)`, the device is:

- Lying **flat** on a surface (Z axis aligned with world Up)
- **Light/LED side (+Y local)** pointing **North**
- **Right edge (+X local)** pointing **East**
- **Top face (+Z local)** pointing **Up**

```
          N (+Y world)
          ↑
          |    LED/Light
    +-----|-----+
    |     |     |
    |     ●     |  → E (+X world)
    |   (USB)   |
    +───────────+
          
    (Device flat, viewed from above)
    USB port faces South at identity
```

## Euler Angles (Rotation About Axes)

The Raw Sensor Data panel displays Euler angles as **rotations about each axis**, starting from the identity position:

| Label | Axis | World Direction | Rotation Sense (Right-Hand Rule) |
|-------|------|-----------------|----------------------------------|
| **↻X** | X axis | East | Thumb points East, fingers curl positive |
| **↻Y** | Y axis | North | Thumb points North, fingers curl positive |
| **↻Z** | Z axis | Up | Thumb points Up, fingers curl positive |

### Physical Interpretation

Starting from identity (flat, +Y=North):

- **↻X = +90°**: Device tilts so the **North side (+Y) rotates upward**, South side down. Like doing a backflip to the North.

- **↻X = -90°**: Device tilts so the **South side rotates upward**, North side down.

- **↻Y = +90°**: Device tilts so the **East side (+X) rotates downward**, West side up. Like doing a cartwheel to the East.

- **↻Y = -90°**: Device tilts so the **West side rotates downward**, East side up.

- **↻Z = +90°**: Device rotates so the **+Y (light) now faces West**. Counterclockwise when viewed from above.

- **↻Z = -90°**: Device rotates so the **+Y (light) now faces East**. Clockwise when viewed from above.

## Quaternion to Euler Conversion

The Euler angles are computed using intrinsic ZYX rotation order:

```kotlin
// Roll (rotation about X axis / East)
val sinr = 2.0 * (qw * qx + qy * qz)
val cosr = 1.0 - 2.0 * (qx * qx + qy * qy)
val rotX = atan2(sinr, cosr)

// Pitch (rotation about Y axis / North)
val sinp = 2.0 * (qw * qy - qz * qx)
val rotY = asin(clamp(sinp, -1, 1))

// Yaw (rotation about Z axis / Up)
val siny = 2.0 * (qw * qz + qx * qy)
val cosy = 1.0 - 2.0 * (qy * qy + qz * qz)
val rotZ = atan2(siny, cosy)
```

## Mounted Configuration

When mounted on a pilot (typical wingsuit configuration):

- For a north-facing wearer, the device attitude in ENU is **+90° about X** from flat identity
- In mounted position:
  - **+X** → East (unchanged)
  - **+Y** → Up (pilot's head direction)
  - **+Z** → South (pilot faces -Z = North)

The quaternion from sensor fusion represents the sensor's navigation-frame
orientation, not the headset's. To predict headset orientation from it,
post-multiply the sensor attitude by the headset-to-sensor mounting rotation.

For the Raw Sensor Data panel, we display **raw ENU Euler angles** without mount compensation, which is useful for:
- Verifying sensor fusion is working correctly
- Debugging device orientation
- Understanding the raw sensor output

Flight displays (HUD, AHRS) should apply mount rotation for pilot-intuitive values.

## Rear Mount Offset Readout

The FlySight Control Point **Show** toggle displays yaw, pitch and roll in
degrees, relative to a nominal rear mount: sensor +X to the wearer's right,
+Y up and +Z backward. The Quest head pose uses +Z forward and +X toward the
wearer's left, so the nominal sensor-to-head rotation is 180° about Y.

The readout uses the physical attitude, not the mesh correction. It reports
head-local Euler angles in Y-X-Z order. The current manual world yaw still
aligns the geographic and Quest tracking frames, so an incorrect world yaw can
look like a mount error. Hold still between poses: the latest received attitude
and current headset pose are not time-synchronized. This is a diagnostic,
not a saved calibration or a GNSS alignment indicator.

On `device-ESKF`, the diagnostic applies a half-turn-about-X change of basis to
the ESKF pose before manual world yaw to address opposite yaw and roll observed
on the headset. It then applies a −90° yaw about world Up (pre-multiplied) to
remove a steady ~+85° heading readout. The yaw correction must be on the world side:
the same rotation on the sensor side rotated the body axes and swapped pitch and roll.
This does not change BLE decoding or the MotionFX rendering path.

### Saving the mount

**Save Mount** (below the readout) stores the current measured offset as a
head-local quaternion in `BASElineXRPrefs` (`MountCalibration`). All three axes are
saved, so set the world heading correctly (±5° buttons, compass needle on North)
before saving; any heading error at that moment is saved as mount yaw. After a
save, the readout shows the residual against the saved mount and should stay near
zero. The saved mount also orients the head-anchored sensor vectors. **Reset**
restores the default: sensor square in the headset strap.

## Quick Reference

| Device Position | Expected Values |
|-----------------|-----------------|
| Flat, LED=North | ↻X≈0°, ↻Y≈0°, ↻Z≈0° |
| Flat, LED=East | ↻X≈0°, ↻Y≈0°, ↻Z≈-90° |
| Flat, LED=West | ↻X≈0°, ↻Y≈0°, ↻Z≈+90° |
| Standing on USB (LED up, facing N) | ↻X≈+90°, ↻Y≈0°, ↻Z≈0° |
| Standing on LED (USB up, facing N) | ↻X≈-90°, ↻Y≈0°, ↻Z≈0° |

## Related Files

- [ImuCorrelator.java](../app/src/main/java/com/platypii/baselinexr/bluetooth/ImuCorrelator.java) - Quaternion parsing
- [SensorDataSystem.kt](../app/src/main/java/com/platypii/baselinexr/SensorDataSystem.kt) - Euler display
- [FusionAhrs.kt](../app/src/main/java/com/platypii/baselinexr/ahrs/FusionAhrs.kt) - Alternative AHRS implementation
- [ble.md](../ble.md) - FlySight 2 BLE protocol documentation
