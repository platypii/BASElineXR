# BASEline XR

BASEline Mixed Reality.

Uses the Meta Quest 3 headset to overlay a 3D terrain model over the real world.
Location comes from a FlySight2 bluetooth GPS unit.
Orientation comes from the Quest headset.

## Installation

In order to install development apps on the quest, you must:

 - Install Meta Quest Developer Hub on your computer
 - Install Android Studio on your computer
 - Enable developer mode on the quest
 - Connect Quest to computer
 - Open Quest Developer Hub, click "Device Manager", click "Set Up New Device"
 - Open Android Studio, open BASElineXR project, click "Run"

## Ground Setup

1. Pair FlySight with Quest:
   - Start BASElineXR on the Quest (with no FlySight paired in Quest Bluetooth settings)
   - Double-tap FlySight button (LED should be pulsing)
   - The app connects and pairs automatically; accept the pairing prompt if one appears
   - (Quest Settings > Bluetooth may not list the FlySight, so pair from the app)
   - After reflashing FlySight firmware with a different GATT table (e.g. developfusion ↔ developESKF), press **Forget** on the Control Point panel, then double-tap the FlySight to re-pair
2. Install app:
   - Install Android Studio
   - Enable developer mode in Quest settings
   - Open BASElineXR project in Android Studio
   - Click run button ▶️ to install
3. Configure Quest (IMPORTANT):
   - Travel Mode: DISABLED
   - ~~Settings > Movement Tracking > Headset Tracking: DISABLED~~ *(this setting was removed from the UI in a recent Horizon OS update)*
   - Instead, run: `adb shell device_config put oculus_shared_vision oculus_travel_mode_aggregator_threshold 1.01` to suppress the tracking-lost popup
4. Verify you are able to receive location data from FlySight
   - Reboot may be required after pairing

![Quest Movement Tracking Settings](screenshots/quest-movement-tracking.jpg)
![Quest Quick Settings](screenshots/quest-quick-settings.jpg)

### Headset Tracking

You should disable headset tracking.

Disabling headset tracking puts the device in 3DOF instead of 6DOF mode. [[source]](https://www.meta.com/en-gb/help/quest/598701621088668/)
This has the unfortunate side-effect of disabling pass-through on the quest home screen (but passthrough still works in BASEline).
Disabling headset tracking prevents the Tracking Lost screen.

If "Headset Tracking" is enabled, the device will lose tracking in flight (or on the plane) and show the tracking lost screen.

WARNING: When the headset loses tracking, it will show a popup **AND DISABLE PASSTHROUGH CAMERA** until you click "continue without tracking".

If you're on the plane, you can use a controller to click "continue without tracking".
But it can be hard to hit, and it is important that you do NOT click "turn on travel mode".

WARNING: Do NOT turn on travel mode! It will disable headset rotation that is needed for BASElineXR. 

![Quest Tracking Lost](screenshots/quest-tracking-lost.jpg)

**IMPORTANT:** This popup is the `TravelModeRecommendationDialogActivity` from `com.oculus.vrshell`.
It appears when 6DOF tracking fails in a moving vehicle. **There is no way to suppress it from
the app** — the dismiss broadcast requires a Meta-signed permission that BASElineXR cannot hold.

The only prevention is keeping **Headset Tracking: OFF** so 6DOF is never attempted.
If the popup re-appears after an OS update, re-disable Headset Tracking in the settings.
See QUEST.md for the full ADB investigation.

## Flight Setup

WARNING: The Quest does NOT know which way is north in relation to the direction you are looking.

This means that the headset and the 3D model are by default NOT aligned.
This results in unexpected behavior where you flying forward results in terrain approaching from the side, or backwards.

BASElineXR has a complicated system to fix alignment before flight.
The blue arrow is always below you, and points toward what the headset _thinks_ is the direction of flight.

**The blue arrow MUST point toward the front of the plane before exit.**

1. On final approach, put on headset
2. Click on BASElineXR HUD to show options menu
3. LOOK at the nose or tail of the plane and click Nose or Tail button
4. Use +/- 5° to fine tune the orientation
5. Click on BASElineXR HUD again to hide options menu

Notes:

 - Left controller hamburger is the ONLY way to force return to home.
 - Meta button + long-press trigger to start/stop recording.

## Configuring a new dropzone

In `VROptions.java` the following options are related to the real world for navigating safely back to the dz:

 - `target`: The target dropzone landing area. A green reticle is drawn with the distance to this target. The altitude is used as ground-level offset for Altitude indicator panel.
 - `minimap`: The lat/lng bounds and drawable resource (satellite image) for the minimap.

## Minimap

The minimap displays a satellite view overlay showing your position and navigation waypoints:

- **Red Arrow**: Your current GPS position and direction of movement (hidden if GPS signal is stale)
- **Green Dot**: Target dropzone landing area (`VROptions.dropzone`)
- **Blue Dot**: Destination waypoint (configurable per scene, typically a summit or landmark)

## Imagery

Source: swisstopo
