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

## "Finding position in room" popup (TravelPathway dialog)

### What it is

The popup titled **"Finding position in room"** with buttons **"Continue without tracking"** and
**"Turn on travel mode"** is the `TravelModeRecommendationDialogActivity` from `com.oculus.vrshell`.
It is triggered when the headset loses 6DOF positional tracking while in a moving vehicle.

**Screenshot**: See `screenshots/quest-tracking-lost.jpg` (same popup, confirmed 2026-07-03).

**It re-appears every time** the headset is put back on because the tracking service restarts on
each proximity-sensor wear event and immediately fails 6DOF initialization in the airplane.

### Why you cannot auto-dismiss it from the app (ADB-confirmed)

Investigated 2026-07-03. The dismiss mechanism is:
- `com.oculus.vrshell.intent.action.SHOW_TRAVEL_PATHWAY` → shows the dialog
- `com.oculus.vrshell.intent.action.DISMISS_TRAVEL_PATHWAY` → dismisses it
- Both handled by `com.oculus.vrshell/.TravelPathwayBroadcastReceiver`

**These broadcasts require `com.oculus.vrshell.permission.TRAVEL_PATHWAY_REQUESTS`**
which is `prot=signature|preinstalled|knownSigner` — only Meta-signed system apps can hold it.
BASElineXR cannot get this permission; attempts are rejected with:
```
Permission Denial: broadcasting ... to .TravelPathwayBroadcastReceiver
requires com.oculus.vrshell.permission.TRAVEL_PATHWAY_REQUESTS
```

No other mechanism (activity launch, content provider, settings key) was found to suppress it.

### Root cause: headset tracking setting is not persisted across wear sessions

**The "Headset Tracking" toggle was REMOVED from the Quest settings UI** in a recent Horizon OS
update (confirmed 2026-07-03 — it does not appear anywhere in the settings menu).
There is no longer a UI way to force 3DOF mode.

### ADB fix: raise the travel mode detection threshold

The popup is triggered by an internal **travel mode aggregator** that uses IMU/camera data to
estimate the probability that the device is in a moving vehicle. When that probability exceeds the
threshold, the popup appears.

Current default: `oculus_travel_mode_aggregator_threshold = 0.99999` (99.999% confidence)

**Setting the threshold to >1.0 makes it impossible for the aggregator to trigger:**
```
adb shell device_config put oculus_shared_vision oculus_travel_mode_aggregator_threshold 1.01
```

Verify:
```
adb shell device_config get oculus_shared_vision oculus_travel_mode_aggregator_threshold
```

Revert if needed:
```
adb shell device_config put oculus_shared_vision oculus_travel_mode_aggregator_threshold 0.99999
```

**Testing required**: go in a moving vehicle or shake the headset aggressively. If the
"Finding position in room" popup no longer appears, this is the fix.

**Persistence**: `device_config` flags survive reboots but may be reset by OS updates.
Re-apply after any Horizon OS update. Consider adding to a setup script (see scripts/).

**Caveat**: this is an internal flag, not a supported API. It could change or stop working
in future OS versions.

### ADB one-shot dismiss (requires device connection)

If connected via USB/WiFi ADB and the dialog is showing:
```
# Won't work from ADB shell (no permission), but included for documentation
adb shell am broadcast -a com.oculus.vrshell.intent.action.DISMISS_TRAVEL_PATHWAY \
    -p com.oculus.vrshell
# → Permission Denial (expected failure)
```

There is no ADB workaround available.

### Logcat to capture when the popup triggers

```
adb shell "nohup logcat -v time -f /sdcard/popup_debug.log &"
# wear headset in moving environment, observe popup
adb shell logcat -d | grep -i "TRAVEL_PATHWAY\|SHOW_TRAVEL\|TravelMode\|trackingservice"
adb pull /sdcard/popup_debug.log
```
