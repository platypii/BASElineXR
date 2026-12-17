package com.platypii.baselinexr

import android.os.Bundle
import android.util.Log
import android.widget.TextView
import com.meta.spatial.castinputforward.CastInputForwardFeature
import com.meta.spatial.core.Entity
import com.meta.spatial.core.SpatialFeature
import com.meta.spatial.datamodelinspector.DataModelInspectorFeature
import com.meta.spatial.debugtools.HotReloadFeature
import com.meta.spatial.ovrmetrics.OVRMetricsDataModel
import com.meta.spatial.ovrmetrics.OVRMetricsFeature
import com.meta.spatial.toolkit.AppSystemActivity
import com.meta.spatial.toolkit.PanelRegistration
import com.meta.spatial.vr.LocomotionSystem
import com.meta.spatial.vr.VRFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.core.net.toUri
import com.meta.spatial.core.PerformanceLevel
import com.meta.spatial.toolkit.PlayerBodyAttachmentSystem
import com.meta.spatial.toolkit.Transform
import com.platypii.baselinexr.location.LocationStatus
import com.platypii.baselinexr.measurements.MLocation
import com.platypii.baselinexr.ui.HudPanelController
import com.platypii.baselinexr.util.PubSub

class BaselineActivity : AppSystemActivity() {

    var glxfLoaded = false
    private val activityScope = CoroutineScope(Dispatchers.Main)
    private var gltfxEntity: Entity? = null
    var terrainSystem: TerrainSystem? = null
    var directionArrowSystem: DirectionArrowSystem? = null
    var hudSystem: HudSystem? = null
    private var flightStatsSystem: FlightStatsSystem? = null
    var speedChartSystem: SpeedChartSystem? = null
    var sensorDataSystem: SensorDataSystem? = null
    var controlPointSystem: ControlPointSystem? = null
    var magCalibrationSystem: com.platypii.baselinexr.calibration.MagCalibrationSystem? = null
    var ahrsSystem: com.platypii.baselinexr.ahrs.AhrsSystem? = null
    var ahrsVisualizationSystem: com.platypii.baselinexr.ahrs.AhrsVisualizationSystem? = null
    var rawSensorVisualizationSystem: com.platypii.baselinexr.sensor.RawSensorVisualizationSystem? = null
    private var targetPanelSystem: TargetPanel? = null
    private var portalSystem: PortalSystem? = null
    var miniMapPanel: MiniMapPanel? = null
    private val gpsTransform = GpsToWorldTransform()
    private var locationSubscriber: PubSub.Subscriber<MLocation>? = null
    private var hudPanelController: HudPanelController? = null

    override fun registerFeatures(): List<SpatialFeature> {
        val features =
            mutableListOf<SpatialFeature>(
                VRFeature(this),
            )
        if (BuildConfig.DEBUG) {
            // Enable CastInputForwardFeature to support forwarding input from your computer into your Meta Quest headset.
            // This makes it possible to iterate on a Spatial SDK app without needing to don/doff the headset.
            // This requires usage of the MQDH Cast feature, which mirrors your headset to your computer.
//            features.add(CastInputForwardFeature(this))
            features.add(HotReloadFeature(this))
            features.add(OVRMetricsFeature(this, OVRMetricsDataModel { numberOfMeshes() }))
            features.add(DataModelInspectorFeature(spatial, this.componentManager))
        }
        return features
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Set CPU/GPU performance to SustainedHigh for better performance
        // This allows CPU level 4-6 and GPU level 3-5
        spatial.setPerformanceLevel(PerformanceLevel.SUSTAINED_HIGH)

        Services.create(this)

        // Load saved adjustments
        Adjustments.loadAdjustments(this)
        com.platypii.baselinexr.sensor.MountCalibration.load(this)

        // Load saved VR mode
        VROptions.loadCurrentMode(this)

        // Load saved dropzone
        DropzoneOptions.loadCurrentDropzone(this)

        // Load saved HUD options
        HudOptions.loadHudOptions(this)

        // Initialize panel controllers
        hudPanelController = HudPanelController(this)

        // Create systems
        hudSystem = HudSystem()
        flightStatsSystem = FlightStatsSystem()
        speedChartSystem = SpeedChartSystem()
        sensorDataSystem = SensorDataSystem()
        controlPointSystem = ControlPointSystem()
        magCalibrationSystem = com.platypii.baselinexr.calibration.MagCalibrationSystem()
        ahrsSystem = com.platypii.baselinexr.ahrs.AhrsSystem()
        ahrsVisualizationSystem = com.platypii.baselinexr.ahrs.AhrsVisualizationSystem()
        rawSensorVisualizationSystem = com.platypii.baselinexr.sensor.RawSensorVisualizationSystem()
        directionArrowSystem = DirectionArrowSystem()
        targetPanelSystem = TargetPanel(gpsTransform)
        portalSystem = PortalSystem(gpsTransform, this)
        miniMapPanel = MiniMapPanel()

        // Register systems
        systemManager.registerSystem(hudSystem!!)
        systemManager.registerSystem(flightStatsSystem!!)
        systemManager.registerSystem(speedChartSystem!!)
        systemManager.registerSystem(sensorDataSystem!!)
        systemManager.registerSystem(controlPointSystem!!)
        systemManager.registerSystem(magCalibrationSystem!!)
        systemManager.registerSystem(ahrsSystem!!)
        systemManager.registerSystem(ahrsVisualizationSystem!!)
        systemManager.registerSystem(rawSensorVisualizationSystem!!)
        systemManager.registerSystem(directionArrowSystem!!)
        systemManager.registerSystem(targetPanelSystem!!)
        systemManager.registerSystem(portalSystem!!)
        systemManager.registerSystem(miniMapPanel!!)

//    val flightPathSystem = FlightPathTrailSystem(this, gpsTransform)
//    systemManager.registerSystem(flightPathSystem)

        // Enable MR mode
        systemManager.findSystem<LocomotionSystem>().enableLocomotion(false)
        scene.enablePassthrough(true)

        // Create and register terrain rendering system
        terrainSystem = TerrainSystem(gpsTransform, this)
        terrainSystem!!.initialize()
        systemManager.registerSystem(terrainSystem!!)

        loadGLXF().invokeOnCompletion {
            glxfLoaded = true
        }
    }

    override fun onStart() {
        super.onStart()
        Services.start(this)
        // Set up centralized location updates
        setupLocationUpdates()
    }

    override fun onStop() {
        Log.i(TAG, "Stopping...")
        // Clean up location subscription
        locationSubscriber?.let { subscriber ->
            Services.location.locationUpdates.unsubscribeMain(subscriber)
            locationSubscriber = null
        }
        super.onStop()
        Services.stop()
    }

    override fun onDestroy() {
        // Clean up all systems that have cleanup methods
        hudSystem?.cleanup()
        flightStatsSystem?.cleanup()
        speedChartSystem?.cleanup()
        sensorDataSystem?.cleanup()
        controlPointSystem?.cleanup()
        ahrsSystem?.destroy()
        terrainSystem?.cleanup()
        directionArrowSystem?.cleanup()
        targetPanelSystem?.cleanup()
        portalSystem?.cleanup()
        miniMapPanel?.cleanup()

        // Clean up panel controllers to prevent memory leaks
        hudPanelController = null

        super.onDestroy()
    }

    override fun onSceneReady() {
        super.onSceneReady()

        scene.setLightingEnvironment(
            ambientColor = VROptions.AMBIENT_COLOR,
            sunColor = VROptions.SUN_COLOR,
            sunDirection = VROptions.SUN_DIRECTION,
            environmentIntensity = VROptions.ENVIRONMENT_INTENSITY
        )
        scene.updateIBLEnvironment("environment.env")
    }

    override fun registerPanels(): List<PanelRegistration> {
        return listOf(
            PanelRegistration(R.layout.hud) {
                config {
                    themeResourceId = R.style.PanelAppThemeTransparent
                    includeGlass = false
                    enableTransparent = true
                }
                panel {
                    hudPanelController?.setupPanel(rootView)
                }
            },
            PanelRegistration(R.layout.flight_stats) {
                config {
                    themeResourceId = R.style.PanelAppThemeTransparent
                    includeGlass = false
                    enableTransparent = true
                }
                panel {
                    // Set up flight stats references
                    val altitudeLabel = rootView?.findViewById<TextView>(R.id.altitude)
                    val otherStatsLabel = rootView?.findViewById<TextView>(R.id.other_stats)
                    flightStatsSystem?.setLabels(altitudeLabel, otherStatsLabel)
                }
            },
            PanelRegistration(R.layout.target_panel) {
                config {
                    themeResourceId = R.style.PanelAppThemeTransparent
                    includeGlass = false
                    enableTransparent = true
                }
                panel {
                    // Set up target panel distance label
                    val distanceLabel = rootView?.findViewById<TextView>(R.id.distance_text)
                    targetPanelSystem?.setLabel(distanceLabel)
                }
            },
            PanelRegistration(R.layout.minimap) {
                config {
                    themeResourceId = R.style.PanelAppThemeTransparent
                    includeGlass = false
                    enableTransparent = true
                }
                panel {
                    // Set up minimap references
                    val minimapImage =
                        rootView?.findViewById<android.widget.ImageView>(R.id.minimap_image)
                    val redDot = rootView?.findViewById<android.view.View>(R.id.red_dot)
                    val blueDot = rootView?.findViewById<android.view.View>(R.id.blue_dot)
                    val greenDot = rootView?.findViewById<android.view.View>(R.id.green_dot)
                    miniMapPanel?.setViews(minimapImage, redDot, blueDot, greenDot)
                    // Update minimap image to match loaded dropzone from SharedPreferences
                    miniMapPanel?.updateMinimapImage()
                }
            },
            PanelRegistration(R.layout.speed_chart) {
                config {
                    themeResourceId = R.style.PanelAppThemeTransparent
                    includeGlass = false
                    enableTransparent = true
                }
                panel {
                    // Set up speed chart references
                    val speedChartLive = rootView?.findViewById<com.platypii.baselinexr.charts.SpeedChartLive>(R.id.speed_chart_live)
                    speedChartSystem?.setSpeedChart(speedChartLive)
                }
            },
            PanelRegistration(R.layout.sensor_data_panel) {
                config {
                    themeResourceId = R.style.PanelAppThemeTransparent
                    includeGlass = false
                    enableTransparent = true
                }
                panel {
                    // Set up sensor data panel references
                    val gyroX = rootView?.findViewById<TextView>(R.id.gyro_x)
                    val gyroY = rootView?.findViewById<TextView>(R.id.gyro_y)
                    val gyroZ = rootView?.findViewById<TextView>(R.id.gyro_z)
                    val accelX = rootView?.findViewById<TextView>(R.id.accel_x)
                    val accelY = rootView?.findViewById<TextView>(R.id.accel_y)
                    val accelZ = rootView?.findViewById<TextView>(R.id.accel_z)
                    val magX = rootView?.findViewById<TextView>(R.id.mag_x)
                    val magY = rootView?.findViewById<TextView>(R.id.mag_y)
                    val magZ = rootView?.findViewById<TextView>(R.id.mag_z)
                    val baroPressure = rootView?.findViewById<TextView>(R.id.baro_pressure)
                    val baroTemp = rootView?.findViewById<TextView>(R.id.baro_temp)
                    val humHumidity = rootView?.findViewById<TextView>(R.id.hum_humidity)
                    val humTemp = rootView?.findViewById<TextView>(R.id.hum_temp)
                    val eulerRoll = rootView?.findViewById<TextView>(R.id.euler_roll)
                    val eulerPitch = rootView?.findViewById<TextView>(R.id.euler_pitch)
                    val eulerYaw = rootView?.findViewById<TextView>(R.id.euler_yaw)
                    val imuRateView = rootView?.findViewById<TextView>(R.id.imu_rate)
                    val magRateView = rootView?.findViewById<TextView>(R.id.mag_rate)
                    val baroRateView = rootView?.findViewById<TextView>(R.id.baro_rate)
                    val humRateView = rootView?.findViewById<TextView>(R.id.hum_rate)
                    val sampleCountView = rootView?.findViewById<TextView>(R.id.sample_count)
                    sensorDataSystem?.setViews(
                        gyroX, gyroY, gyroZ,
                        accelX, accelY, accelZ,
                        magX, magY, magZ,
                        baroPressure, baroTemp,
                        humHumidity, humTemp,
                        eulerRoll, eulerPitch, eulerYaw,
                        imuRateView, magRateView, baroRateView, humRateView,
                        sampleCountView
                    )
                }
            },
            PanelRegistration(R.layout.control_point_panel) {
                config {
                    themeResourceId = R.style.PanelAppThemeTransparent
                    includeGlass = false
                    enableTransparent = true
                    layoutWidthInDp = 600f
                    layoutHeightInDp = 1400f
                }
                panel {
                    // Set up control point panel references
                    val connectionStatus = rootView?.findViewById<TextView>(R.id.connection_status)
                    val deviceMode = rootView?.findViewById<TextView>(R.id.device_mode)
                    val firmwareVersion = rootView?.findViewById<TextView>(R.id.firmware_version)
                    val deviceId = rootView?.findViewById<TextView>(R.id.device_id)
                    val pinnedDevice = rootView?.findViewById<TextView>(R.id.pinned_device)
                    val unpinButton = rootView?.findViewById<android.widget.Button>(R.id.unpin_button)
                    val dividerStatus = rootView?.findViewById<TextView>(R.id.divider_status)
                    val responseLog = rootView?.findViewById<TextView>(R.id.response_log)
                    val setSleepButton = rootView?.findViewById<android.widget.Button>(R.id.set_sleep_button)
                    val setActiveButton = rootView?.findViewById<android.widget.Button>(R.id.set_active_button)
                    val showRawButton = rootView?.findViewById<android.widget.Button>(R.id.show_raw_button)
                    val relativeQuaternion = rootView?.findViewById<TextView>(R.id.relative_quaternion)
                    val mountCalibrationRow = rootView?.findViewById<android.view.View>(R.id.mount_calibration_row)
                    val savedMount = rootView?.findViewById<TextView>(R.id.saved_mount)
                    val saveMountButton = rootView?.findViewById<android.widget.Button>(R.id.save_mount_button)
                    val resetMountButton = rootView?.findViewById<android.widget.Button>(R.id.reset_mount_button)
                    val setDividersButton = rootView?.findViewById<android.widget.Button>(R.id.set_dividers_button)
                    val getDividersButton = rootView?.findViewById<android.widget.Button>(R.id.get_dividers_button)
                    val getFwButton = rootView?.findViewById<android.widget.Button>(R.id.get_fw_button)
                    val getDeviceIdButton = rootView?.findViewById<android.widget.Button>(R.id.get_device_id_button)
                    val getSensorOdrsButton = rootView?.findViewById<android.widget.Button>(R.id.get_sensor_odrs_button)
                    val getRatesButton = rootView?.findViewById<android.widget.Button>(R.id.get_rates_button)
                    val getBleBudgetButton = rootView?.findViewById<android.widget.Button>(R.id.get_ble_budget_button)
                    val extSyncValueInput = rootView?.findViewById<android.widget.EditText>(R.id.ext_sync_value)
                    val setExtSyncButton = rootView?.findViewById<android.widget.Button>(R.id.set_ext_sync_button)
                    val gnssModelLabel = rootView?.findViewById<TextView>(R.id.gnss_model_label)
                    val gnssModelPrevButton = rootView?.findViewById<android.widget.Button>(R.id.gnss_model_prev)
                    val gnssModelNextButton = rootView?.findViewById<android.widget.Button>(R.id.gnss_model_next)
                    val gnssModelSetButton = rootView?.findViewById<android.widget.Button>(R.id.set_gnss_model_button)
                    val gnssRateLabel = rootView?.findViewById<TextView>(R.id.gnss_rate_label)
                    val gnssRatePrevButton = rootView?.findViewById<android.widget.Button>(R.id.gnss_rate_prev)
                    val gnssRateNextButton = rootView?.findViewById<android.widget.Button>(R.id.gnss_rate_next)
                    val gnssRateSetButton = rootView?.findViewById<android.widget.Button>(R.id.set_gnss_rate_button)
                    
                    // Sensor config: ODR (TextView), Divider (TextView + dec/inc buttons), Rate, Set
                    val baroOdr = rootView?.findViewById<TextView>(R.id.sensor_baro_odr)
                    val baroDivider = rootView?.findViewById<TextView>(R.id.sensor_baro_divider)
                    val baroDivDec = rootView?.findViewById<android.widget.Button>(R.id.sensor_baro_div_dec)
                    val baroDivInc = rootView?.findViewById<android.widget.Button>(R.id.sensor_baro_div_inc)
                    val baroRate = rootView?.findViewById<TextView>(R.id.sensor_baro_rate)
                    val baroSet = rootView?.findViewById<android.widget.Button>(R.id.sensor_baro_set)
                    
                    val humOdr = rootView?.findViewById<TextView>(R.id.sensor_hum_odr)
                    val humDivider = rootView?.findViewById<TextView>(R.id.sensor_hum_divider)
                    val humDivDec = rootView?.findViewById<android.widget.Button>(R.id.sensor_hum_div_dec)
                    val humDivInc = rootView?.findViewById<android.widget.Button>(R.id.sensor_hum_div_inc)
                    val humRate = rootView?.findViewById<TextView>(R.id.sensor_hum_rate)
                    val humSet = rootView?.findViewById<android.widget.Button>(R.id.sensor_hum_set)
                    
                    val accelOdr = rootView?.findViewById<TextView>(R.id.sensor_accel_odr)
                    val accelDivider = rootView?.findViewById<TextView>(R.id.sensor_accel_divider)
                    val accelDivDec = rootView?.findViewById<android.widget.Button>(R.id.sensor_accel_div_dec)
                    val accelDivInc = rootView?.findViewById<android.widget.Button>(R.id.sensor_accel_div_inc)
                    val accelRate = rootView?.findViewById<TextView>(R.id.sensor_accel_rate)
                    val accelSet = rootView?.findViewById<android.widget.Button>(R.id.sensor_accel_set)
                    
                    val gyroOdr = rootView?.findViewById<TextView>(R.id.sensor_gyro_odr)
                    val gyroDivider = rootView?.findViewById<TextView>(R.id.sensor_gyro_divider)
                    val gyroDivDec = rootView?.findViewById<android.widget.Button>(R.id.sensor_gyro_div_dec)
                    val gyroDivInc = rootView?.findViewById<android.widget.Button>(R.id.sensor_gyro_div_inc)
                    val gyroRate = rootView?.findViewById<TextView>(R.id.sensor_gyro_rate)
                    val gyroSet = rootView?.findViewById<android.widget.Button>(R.id.sensor_gyro_set)
                    
                    val magOdr = rootView?.findViewById<TextView>(R.id.sensor_mag_odr)
                    val magDivider = rootView?.findViewById<TextView>(R.id.sensor_mag_divider)
                    val magDivDec = rootView?.findViewById<android.widget.Button>(R.id.sensor_mag_div_dec)
                    val magDivInc = rootView?.findViewById<android.widget.Button>(R.id.sensor_mag_div_inc)
                    val magRate = rootView?.findViewById<TextView>(R.id.sensor_mag_rate)
                    val magSet = rootView?.findViewById<android.widget.Button>(R.id.sensor_mag_set)

                    val attOdr = rootView?.findViewById<TextView>(R.id.sensor_att_odr)
                    val attDivider = rootView?.findViewById<TextView>(R.id.sensor_att_divider)
                    val attDivDec = rootView?.findViewById<android.widget.Button>(R.id.sensor_att_div_dec)
                    val attDivInc = rootView?.findViewById<android.widget.Button>(R.id.sensor_att_div_inc)
                    val attRate = rootView?.findViewById<TextView>(R.id.sensor_att_rate)
                    val attSet = rootView?.findViewById<android.widget.Button>(R.id.sensor_att_set)
                    
                    controlPointSystem?.setViews(
                        connectionStatus,
                        deviceMode,
                        firmwareVersion,
                        deviceId,
                        pinnedDevice,
                        unpinButton,
                        dividerStatus,
                        responseLog,
                        setSleepButton,
                        setActiveButton,
                        showRawButton,
                        relativeQuaternion,
                        mountCalibrationRow,
                        savedMount,
                        saveMountButton,
                        resetMountButton,
                        setDividersButton,
                        getDividersButton,
                        getFwButton,
                        getDeviceIdButton,
                        getSensorOdrsButton,
                        getRatesButton,
                        getBleBudgetButton,
                        extSyncValueInput,
                        setExtSyncButton,
                        gnssModelLabel,
                        gnssModelPrevButton,
                        gnssModelNextButton,
                        gnssModelSetButton,
                        gnssRateLabel,
                        gnssRatePrevButton,
                        gnssRateNextButton,
                        gnssRateSetButton,
                        // Sensor config views: odr, divider, dec, inc, rate, set
                        baroOdr, baroDivider, baroDivDec, baroDivInc, baroRate, baroSet,
                        humOdr, humDivider, humDivDec, humDivInc, humRate, humSet,
                        accelOdr, accelDivider, accelDivDec, accelDivInc, accelRate, accelSet,
                        gyroOdr, gyroDivider, gyroDivDec, gyroDivInc, gyroRate, gyroSet,
                        magOdr, magDivider, magDivDec, magDivInc, magRate, magSet,
                        attOdr, attDivider, attDivDec, attDivInc, attRate, attSet
                    )
                }
            },
            PanelRegistration(R.layout.mag_calibration_panel) {
                config {
                    themeResourceId = R.style.PanelAppThemeTransparent
                    includeGlass = false
                    enableTransparent = true
                }
                panel {
                    // Set up mag calibration panel references
                    val sampleCount = rootView?.findViewById<TextView>(R.id.sample_count)
                    val offsetX = rootView?.findViewById<TextView>(R.id.offset_x)
                    val offsetY = rootView?.findViewById<TextView>(R.id.offset_y)
                    val offsetZ = rootView?.findViewById<TextView>(R.id.offset_z)
                    val magnitude = rootView?.findViewById<TextView>(R.id.magnitude)
                    val sphericity = rootView?.findViewById<TextView>(R.id.sphericity)
                    val quality = rootView?.findViewById<TextView>(R.id.quality)
                    val softIronMatrix = rootView?.findViewById<TextView>(R.id.soft_iron_matrix)
                    val calibrationType = rootView?.findViewById<TextView>(R.id.calibration_type)
                    val calibrationStatus = rootView?.findViewById<TextView>(R.id.calibration_status)
                    val hardIronButton = rootView?.findViewById<android.widget.Button>(R.id.hard_iron_button)
                    val softIronButton = rootView?.findViewById<android.widget.Button>(R.id.soft_iron_button)
                    val clearButton = rootView?.findViewById<android.widget.Button>(R.id.clear_button)
                    val applyHardIronButton = rootView?.findViewById<android.widget.Button>(R.id.apply_hard_iron_button)
                    val applyFullButton = rootView?.findViewById<android.widget.Button>(R.id.apply_full_button)
                    magCalibrationSystem?.setViews(
                        sampleCount,
                        offsetX, offsetY, offsetZ,
                        magnitude, sphericity, quality,
                        softIronMatrix, calibrationType, calibrationStatus,
                        hardIronButton, softIronButton, clearButton,
                        applyHardIronButton, applyFullButton
                    )
                }
            },
            PanelRegistration(R.layout.ahrs_panel) {
                config {
                    themeResourceId = R.style.PanelAppThemeTransparent
                    includeGlass = false
                    enableTransparent = true
                }
                panel {
                    // Set up AHRS panel references
                    val gainSlider = rootView?.findViewById<android.widget.SeekBar>(R.id.gain_slider)
                    val gainValue = rootView?.findViewById<TextView>(R.id.gain_value)
                    val accelRejectSlider = rootView?.findViewById<android.widget.SeekBar>(R.id.accel_reject_slider)
                    val accelRejectValue = rootView?.findViewById<TextView>(R.id.accel_reject_value)
                    val magRejectSlider = rootView?.findViewById<android.widget.SeekBar>(R.id.mag_reject_slider)
                    val magRejectValue = rootView?.findViewById<TextView>(R.id.mag_reject_value)
                    val accelStatus = rootView?.findViewById<TextView>(R.id.accel_status)
                    val accelError = rootView?.findViewById<TextView>(R.id.accel_error)
                    val magStatus = rootView?.findViewById<TextView>(R.id.mag_status)
                    val magError = rootView?.findViewById<TextView>(R.id.mag_error)
                    val ahrsState = rootView?.findViewById<TextView>(R.id.ahrs_state)
                    val biasX = rootView?.findViewById<TextView>(R.id.bias_x)
                    val biasY = rootView?.findViewById<TextView>(R.id.bias_y)
                    val biasZ = rootView?.findViewById<TextView>(R.id.bias_z)
                    val biasStatus = rootView?.findViewById<TextView>(R.id.bias_status)
                    val biasProgress = rootView?.findViewById<TextView>(R.id.bias_progress)
                    val gyroMagnitude = rootView?.findViewById<TextView>(R.id.gyro_magnitude)
                    val gyroThreshold = rootView?.findViewById<TextView>(R.id.gyro_threshold)
                    val headingView = rootView?.findViewById<TextView>(R.id.heading)
                    val pitchView = rootView?.findViewById<TextView>(R.id.pitch)
                    val rollView = rootView?.findViewById<TextView>(R.id.roll)
                    ahrsSystem?.setViews(
                        gainSlider, gainValue,
                        accelRejectSlider, accelRejectValue,
                        magRejectSlider, magRejectValue,
                        accelStatus, accelError,
                        magStatus, magError,
                        ahrsState,
                        biasX, biasY, biasZ,
                        biasStatus, biasProgress,
                        gyroMagnitude, gyroThreshold,
                        headingView, pitchView, rollView
                    )
                    
                    // Playback controls
                    val btnPlay = rootView?.findViewById<android.widget.Button>(R.id.btn_play)
                    val btnPause = rootView?.findViewById<android.widget.Button>(R.id.btn_pause)
                    val btnReset = rootView?.findViewById<android.widget.Button>(R.id.btn_reset)
                    val playbackTimeView = rootView?.findViewById<TextView>(R.id.playback_time)
                    val playbackSlider = rootView?.findViewById<android.widget.SeekBar>(R.id.playback_slider)
                    val speedSpinner = rootView?.findViewById<android.widget.Spinner>(R.id.speed_spinner)
                    ahrsSystem?.setPlaybackViews(
                        btnPlay, btnPause, btnReset,
                        playbackTimeView, playbackSlider, speedSpinner
                    )
                }
            })
    }

    private fun loadGLXF(): Job {
        gltfxEntity = Entity.create()
        return activityScope.launch {
            try {
                glXFManager.inflateGLXF(
                    "apk:///scenes/Composition.glxf".toUri(),
                    rootEntity = gltfxEntity!!,
                    keyName = GLXF_SCENE
                )
                glxfLoaded = true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load GLXF scene: scenes/Composition.glxf. Make sure to export the scene from Meta Spatial Editor.", e)
            }
        }
    }

    // Handles clicking nose or tail
    fun handleOrientationButton(isForward: Boolean) {
        // Get current head transform to determine yaw
        val head = systemManager
            .tryFindSystem<PlayerBodyAttachmentSystem>()
            ?.tryGetLocalPlayerAvatarBody()
            ?.head
        head?.let {
            val headTransform = it.tryGetComponent<Transform>()
            headTransform?.let { transform ->
                val currentHeadYaw = SpatialUtils.extractYawFromQuaternion(transform.transform.q)

                // Get current location with velocity data
                val currentLocation = Services.location.lastLoc
                currentLocation?.let { loc ->
                    // Calculate velocity bearing (direction of movement)
                    val velocityBearing = loc.bearing() // This returns degrees
                    val velocityBearingRad = Math.toRadians(velocityBearing)

                    // Set yaw adjustment so that when looking in velocity direction, world is oriented north
                    // We want: head_direction + yaw_adjustment = north (0)
                    // So: yaw_adjustment = -head_direction + velocity_to_north_correction
                    val orientationOffset = if (isForward) 0.0 else Math.PI
                    Adjustments.yawAdjustment = (orientationOffset + currentHeadYaw - velocityBearingRad).toFloat()
                    Adjustments.saveYawAdjustment(this@BaselineActivity)

//                    Log.d(TAG, "Orient head: " + currentHeadYaw + " vel: " + velocityBearingRad + " yawAdj: " + Adjustments.yawAdjustment)
                }
            }
        }
    }

    private fun setupLocationUpdates() {
        // Use explicit Subscriber type to avoid Kotlin SAM adapter identity issues
        locationSubscriber = PubSub.Subscriber { loc ->
            Log.d(TAG, "Location: $loc")

            // Update GPS transform origin
            gpsTransform.setOrigin(loc)

            // Update LocationStatus helper
            LocationStatus.updateStatus(this)

            // Auto-detect dropzone from GPS (only if set to Auto)
            if (DropzoneOptions.autoDetect(loc.latitude, loc.longitude)) {
                Log.i(TAG, "Auto-detected dropzone: ${DropzoneOptions.current?.name}")
                miniMapPanel?.updateMinimapImage()
            }
        }
        Services.location.locationUpdates.subscribeMain(locationSubscriber!!)
    }

    companion object {
        const val TAG = "BaselineActivity"
        const val GLXF_SCENE = "GLXF_SCENE"
    }

}
