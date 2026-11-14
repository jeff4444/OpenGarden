package me.kavishdevar.librepods

import android.app.Application
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.room3.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.core.utils.GestureFeedback
import me.kavishdevar.librepods.database.LibrePodsDatabase
import me.kavishdevar.librepods.presentation.overlays.IslandWindow
import me.kavishdevar.librepods.presentation.overlays.ProximityCardWindow
import me.kavishdevar.librepods.repository.AppDataRepository
import me.kavishdevar.librepods.repository.AppleRepository
import me.kavishdevar.librepods.repository.HeartRateRepository
import me.kavishdevar.librepods.repository.RecordingRepository
import me.kavishdevar.librepods.repository.WidgetConfigRepository
import me.kavishdevar.librepods.services.LibrePodsAccessibilityService

/** Saved settings have been moved to OpenGarden's look (see onCreate). */
private const val GARDEN_LOOK = "garden_look_v2"

class LibrePodsApplication: Application() {
    lateinit var database: LibrePodsDatabase
        private set

    val appleRepository by lazy { AppleRepository(database.appleDao()) }
    val appDataRepository by lazy { AppDataRepository(database.appSettingsDao(), database.appStateDao()) }
    val widgetConfigRepository by lazy { WidgetConfigRepository(database.widgetConfigDao()) }

    val recordingRepository by lazy { RecordingRepository(applicationContext) }
    val heartRateRepository by lazy { HeartRateRepository(database.heartRateDao()) }

    val healthConnectClient: HealthConnectClient? by lazy {
        val status = HealthConnectClient.getSdkStatus(this)
        if (status == HealthConnectClient.SDK_AVAILABLE) {
            HealthConnectClient.getOrCreate(this)
        } else {
            null
        }
    }

    /** This phone's garden: its devices, and the links to them. */
    val garden by lazy { dev.opengarden.app.GardenHost(this) }

    lateinit var islandWindow: IslandWindow
        private set

    lateinit var proximityCardWindow: ProximityCardWindow
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        System.loadLibrary("hiddenapi")

        database = Room.databaseBuilder(
            applicationContext,
            LibrePodsDatabase::class.java,
            "librepods.db"
        ).build()

        runBlocking(Dispatchers.IO) {
            appDataRepository.awaitInitialized()
        }

        // Once: settings saved before the pages from LibrePods took OpenGarden's look still carry
        // LibrePods' own look (its segmented Material lists, Roboto Flex and blue). Move them to the
        // garden's: cards with hairlines, Inter and green. A choice made after this is the
        // person's own and stays.
        val looks = getSharedPreferences("opengarden", MODE_PRIVATE)
        if (!looks.getBoolean(GARDEN_LOOK, false)) {
            appDataRepository.updateSettings { saved ->
                saved.copy(
                    designSystem = me.kavishdevar.librepods.data.app.DesignSystem.Apple,
                    iconStyle = me.kavishdevar.librepods.data.app.IconStyle.Apple,
                    fontSettings = saved.fontSettings.copy(fontFamilyOption = me.kavishdevar.librepods.data.app.FontFamilyOption.Inter),
                    overrideMaterialColor = if (saved.overrideMaterialColor == androidx.compose.ui.graphics.Color(0xFF007AFF)) androidx.compose.ui.graphics.Color(0xFF1A7F45) else saved.overrideMaterialColor,
                )
            }
            looks.edit().putBoolean(GARDEN_LOOK, true).apply()
        }

        islandWindow = IslandWindow(applicationContext, appDataRepository.settings.value)
        proximityCardWindow = ProximityCardWindow(applicationContext, appDataRepository.settings.value)

        scope.launch {
            LibrePodsAccessibilityService.instance.collect {
                Log.d("LibrePodsApplication", "LibrePodsAccessibilityService instance: $it")
                islandWindow.updateContext(it?: applicationContext)
                proximityCardWindow.updateContext(it?: applicationContext)
            }
        }

        scope.launch {
            appDataRepository.settings.collect {
                islandWindow.updateSettings(it)
                proximityCardWindow.updateSettings(it)
            }
        }

        GestureFeedback.init(this)

        // Opens the saved garden and starts linking to its other devices.
        garden
        // Connects to the phone's helper (the shared clipboard's hands) if it has been set up;
        // until then this only waits for setup.
        garden.helper.start()

        super.onCreate()
    }
}
