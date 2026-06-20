# Quest Debugging Notes

## Advanced administration

Set BASElineXR as the default home activity:

Register for BOOT_COMPLETED.
- `<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED"/>`
- Receive `android.intent.action.BOOT_COMPLETED`

Off to Meta Home -> 18s
Off to BaselineXR -> 28s

List boot services:

```
adb shell pm query-receivers --user 0 --components -a android.intent.action.BOOT_COMPLETED
```

Disable unnecessary services for slightly faster boot time:

```
adb shell pm disable-user --user 0 com.google.android.apps.youtube.vr.oculus
adb shell pm disable-user --user 0 com.oculus.assistant
adb shell pm disable-user --user 0 com.oculus.avatareditor
adb shell pm disable-user --user 0 com.oculus.firsttimenux
adb shell pm disable-user --user 0 com.oculus.igvr
adb shell pm disable-user --user 0 com.oculus.panelapp.library
adb shell pm disable-user --user 0 com.oculus.store
adb shell pm disable-user --user 0 com.oculus.tv
adb shell pm disable-user -0 com.oculus.nux.ota
Package com.oculus.socialplatform new state: disabled-user
```

Get GPU memory usage:

```
adb shell gpumeminfo -l
```

Persist android logcat to a file:

```
adb shell "nohup logcat -v time -f /sdcard/persisted.log &"
```

Retrieve log file:

```
adb pull /sdcard/persisted.log
```

### Things that don't work:

```
./gradlew assembleRelease
adb uninstall com.platypii.baselinexr
adb install ./app/build/intermediates/apk/debug/app-debug.apk

adb shell cmd role add-role-holder --user 0 android.app.role.HOME com.platypii.baselinexr

adb shell pm disable-user com.oculus.vrshell
adb shell cmd package set-home-activity com.platypii.baselinexr/.BaselineActivity

adb shell setprop persist.debug.oculus.autolaunch com.platypii.baselinexr/.BaselineActivity
```

Restore Oculus Home as the default home activity:

```
adb shell pm enable com.oculus.vrshell
adb shell cmd package set-home-activity com.oculus.vrshell/com.oculus.vrshell.MainActivity
```

Current home:

```
$ adb shell cmd role get-role-holders --user 0 android.app.role.HOME
com.oculus.systemux
```

Removing this causes "social features disabled" popup:

```
adb shell pm disable-user --user 0 com.oculus.socialplatform
```

If you remove permission `oculus.software.handtracking` you will get a "Switch to Controllers" popup.
Ignore the deprecation warning in logcat `HANDTRACKING: Deprecated Manifest Permission request for com.platypii.baselinexr please update to 'horizonos.permission.HAND_TRACKING'`.

## "Disable room movement" popup (new behavior in recent Horizon OS)

### What it is

After a Horizon OS update (approximately v65+), a new popup appears when the headset detects
vehicle/airplane motion via the IMU. It says something like **"Disable room movement"** and the
passthrough feed becomes unstable/warped while it is on screen.

This is separate from the old **"Tracking Lost"** dialog. The old dialog only appeared when 6DOF
tracking was fully lost. The new popup is a **proactive vehicle-motion detection** system that
triggers from accelerometer data, and it can appear even when Headset Tracking is already disabled
in settings.

**Two known problems with this popup:**
1. It is hard/impossible to click while in motion (airplane banking, freefall)
2. After clicking "Disable", the controller pointer/ray-cast breaks and the in-app orientation menu
   is unreachable

### Immediate diagnosis steps

**1. Check if the OS update re-enabled Headset Tracking**

OS updates sometimes silently reset the Movement Tracking setting back to ON.
Check: Settings → Movement Tracking → Headset Tracking → must be **OFF**

Via ADB:
```
# Check current state
adb shell settings get global headset_tracking_enabled

# Force disable if it was reset to 1
adb shell settings put global headset_tracking_enabled 0
```

**2. Check current Horizon OS version**
```
adb shell getprop ro.build.version.release
adb shell getprop ro.build.description
```

**3. Capture logcat to identify what triggers the popup**

Connect via WiFi ADB, then put the headset on the plane before the jump:
```
adb shell "nohup logcat -v time -f /sdcard/popup_debug.log &"
# ...reproduce popup...
adb logcat -d | grep -i "tracking\|movement\|stationary\|boundary\|boundaryless"
```

The log tag will identify whether this is the BOUNDARYLESS_APP confirmation dialog
(which used to only show once) or a new vehicle-detection subsystem.

### Possible root causes

1. **BOUNDARYLESS_APP confirmation dialog changed**: The manifest already has
   `com.oculus.feature.BOUNDARYLESS_APP` set to `required=true`. In older Horizon OS this
   confirmation was shown once and remembered. A newer OS version may have changed it to
   re-appear after each reboot/update or more frequently.

2. **New vehicle-detection subsystem**: Horizon OS may have added a dedicated IMU-based
   vehicle detection feature that shows this popup regardless of headset tracking settings.

3. **Headset tracking re-enabled by OS update**: The simplest explanation — the OS update
   reset the Headset Tracking setting to ON, causing the old-style tracking loss to now trigger,
   but with new popup wording.

### Why the pointer breaks after clicking "Disable"

When the OS switches the tracking mode mid-session (6DOF → stationary/3DOF), the Spatial SDK's
controller input system can enter a bad state. The controller pose may be invalid until the
controllers are moved, or the system may switch the input mode in a way that disables ray-casting.

Currently BASElineXR has no code to handle mid-session tracking mode transitions. If this is
the root cause, we need to add handling for `XrSessionState` changes or focus-change callbacks
to re-initialize the input system.

### Workaround (once root cause is confirmed)

If the popup is the BOUNDARYLESS_APP confirmation re-triggering, there may be a new manifest
flag or developer setting to suppress it. Candidates to test once root cause is confirmed:
- A new `<meta-data android:name="com.oculus.feature.BOUNDARYLESS_APP_PERSIST" .../>` tag
- `adb shell settings put secure boundaryless_confirmed 1` or similar
- Disabling the `com.oculus.guardian` package via ADB (risky — may break other things)

### See also

- README.md Ground Setup section for the correct pre-flight configuration
- The old "Tracking Lost" screen is documented at screenshots/quest-tracking-lost.jpg
