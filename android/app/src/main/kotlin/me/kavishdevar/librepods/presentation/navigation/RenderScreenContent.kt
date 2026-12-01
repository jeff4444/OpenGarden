package me.kavishdevar.librepods.presentation.navigation

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation3.runtime.NavBackStack
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.data.updates.updates
import dev.opengarden.app.AddDeviceRoute
import dev.opengarden.app.AllowRoute
import dev.opengarden.app.ClipboardSetupRoute
import dev.opengarden.app.DevicePageRoute
import dev.opengarden.app.GardenRoute
import dev.opengarden.app.JoinScanRoute
import dev.opengarden.app.MacScanRoute
import dev.opengarden.app.WelcomeRoute
import me.kavishdevar.librepods.presentation.screens.OpenSourceLicensesScreen
import me.kavishdevar.librepods.presentation.screens.ReleaseNotesScreen
import me.kavishdevar.librepods.presentation.screens.apple.AccessibilitySettingsScreen
import me.kavishdevar.librepods.presentation.screens.apple.AppleSettingsRoute
import me.kavishdevar.librepods.presentation.screens.apple.CallControlScreen
import me.kavishdevar.librepods.presentation.screens.apple.DebugRoute
import me.kavishdevar.librepods.presentation.screens.apple.EqualizerRoute
import me.kavishdevar.librepods.presentation.screens.apple.HeadTrackingScreen
import me.kavishdevar.librepods.presentation.screens.apple.HearingAidAdjustmentsScreen
import me.kavishdevar.librepods.presentation.screens.apple.HearingAidScreen
import me.kavishdevar.librepods.presentation.screens.apple.HearingProtectionScreen
import me.kavishdevar.librepods.presentation.screens.apple.HeartRateRoute
import me.kavishdevar.librepods.presentation.screens.apple.LongPress
import me.kavishdevar.librepods.presentation.screens.apple.StemPressScreen
import me.kavishdevar.librepods.core.data.StemPressType
import me.kavishdevar.librepods.presentation.screens.apple.MicrophoneSettingsRoute
import me.kavishdevar.librepods.presentation.screens.apple.OverlaySettingsRoute
import me.kavishdevar.librepods.presentation.screens.apple.ProxConnectSettingsRoute
import me.kavishdevar.librepods.presentation.screens.apple.RecordingScreenRoute
import me.kavishdevar.librepods.presentation.screens.apple.RenameScreen
import me.kavishdevar.librepods.presentation.screens.apple.TransparencySettingsScreen
import me.kavishdevar.librepods.presentation.screens.apple.UpdateHearingTestRoute
import me.kavishdevar.librepods.presentation.screens.apple.VersionScreen
import me.kavishdevar.librepods.presentation.screens.settings.AppAccessibilitySettingsRoute
import me.kavishdevar.librepods.presentation.screens.settings.AppSettingsScreen
import me.kavishdevar.librepods.presentation.screens.settings.BLESettingsScreenRoute
import me.kavishdevar.librepods.presentation.screens.settings.appearance.AppAppearanceSettingsRoute
import me.kavishdevar.librepods.presentation.screens.settings.appearance.AppColorSettingsRoute
import me.kavishdevar.librepods.presentation.screens.settings.appearance.HazeSettingsRoute
import me.kavishdevar.librepods.presentation.screens.settings.island.IslandCompactCustomizeRoute
import me.kavishdevar.librepods.presentation.screens.settings.island.IslandCompactSizeAndPositionRoute
import me.kavishdevar.librepods.presentation.screens.settings.island.IslandExpandedCustomizeRoute
import me.kavishdevar.librepods.presentation.screens.settings.island.IslandExpandedSizeAndPositionRoute
import me.kavishdevar.librepods.presentation.screens.settings.island.IslandSettingsRoute
import me.kavishdevar.librepods.presentation.screens.settings.proxcard.ProximityCardCustomizeRoute
import me.kavishdevar.librepods.presentation.screens.settings.proxcard.ProximityCardSizeAndPositionRoute
import me.kavishdevar.librepods.presentation.viewmodel.AppSettingsViewModel
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.repository.AppDataRepository
import me.kavishdevar.librepods.repository.HeartRateRepository
import me.kavishdevar.librepods.repository.RecordingRepository


private fun createAppleViewModelFactory(
    device: AppleDevice,
    appDataRepository: AppDataRepository,
    recordingRepository: RecordingRepository,
    heartRateRepository: HeartRateRepository
): ViewModelProvider.Factory = viewModelFactory {
    initializer {
        AppleViewModel(
            device = device,
            appDataRepository = appDataRepository,
            recordingRepository = recordingRepository,
            heartRateRepository = heartRateRepository
        )
    }
}

@Composable
fun RenderScreenContent(
    screen: Screen,
    backStack: NavBackStack<Screen>,
    backRequests: Channel<CompletableDeferred<Unit>>,
    devices: Map<MacAddress, Device<*, *, *>>,
    appDataRepository: AppDataRepository,
    recordingRepository: RecordingRepository,
    heartRateRepository: HeartRateRepository,
    showReleaseNotes: Boolean,
    updatesShown: () -> Unit,
    onboardingComplete: () -> Unit
) {
    val navigate: (Screen) -> Unit = { target -> if (target !in backStack) backStack.add(target) } // prevents multiple clicks while transitioning
    // Nothing to buy in OpenGarden. Screens still take this until they are redrawn.
    fun navigateToPurchase() {}

    val navigateBack: (() -> Unit)? = if (backStack.size > 1) {
        {
            val completed = CompletableDeferred<Unit>()
            backRequests.trySend(completed)
        }
    } else null

    fun earbudsPage(macAddress: MacAddress): Screen? = when (devices[macAddress]) {
        is AppleDevice -> Screen.AppleScreen(macAddress)
        is me.kavishdevar.librepods.core.devices.PixelBudsDevice -> Screen.PixelBudsScreen(macAddress)
        else -> null
    }

    /** Leaves only [root] to go back to. */
    fun restartAt(root: Screen) {
        if (root !in backStack) backStack.add(root)
        backStack.removeAll { it != root }
    }

    when (screen) {
        Screen.Welcome -> WelcomeRoute(
            onStarted = { restartAt(if (appDataRepository.state.value.hasCompletedOnboarding) Screen.Garden else Screen.Allow(joined = false)) },
            onJoin = { navigate(Screen.JoinScan) },
        )

        Screen.JoinScan -> JoinScanRoute(
            onJoined = { restartAt(if (appDataRepository.state.value.hasCompletedOnboarding) Screen.Garden else Screen.Allow(joined = true)) },
            onBack = { backStack.remove(screen) },
        )

        is Screen.Allow -> {
            val context = androidx.compose.ui.platform.LocalContext.current
            AllowRoute(
                joined = screen.joined,
                onDone = {
                    onboardingComplete()
                    // The last step is optional and one-time: offered once, here (in the full
                    // build; the Play build has no helper to set up).
                    val setUp = !dev.opengarden.helper.HelperLaunch.AVAILABLE || dev.opengarden.helper.HelperLink.of(context).isSetUp()
                    restartAt(if (setUp) Screen.Garden else Screen.ClipboardSetup(inSetup = true, joined = screen.joined))
                },
            )
        }

        is Screen.ClipboardSetup -> ClipboardSetupRoute(
            inSetup = screen.inSetup,
            joined = screen.joined,
            onDone = { if (screen.inSetup) restartAt(Screen.Garden) else backStack.remove(screen) },
            onBack = if (screen.inSetup) null else ({ backStack.remove(screen) }),
        )

        Screen.Garden -> GardenRoute(
            devices = devices,
            onSettings = { navigate(Screen.AppSettings) },
            onEarbudsPage = { macAddress -> earbudsPage(macAddress)?.let(navigate) },
            onDevice = { id -> navigate(Screen.GardenDevice(id)) },
            onAdd = { navigate(Screen.AddDevice) },
        )

        Screen.AddDevice -> AddDeviceRoute(
            onClose = { backStack.remove(screen) },
            onScanMac = { navigate(Screen.MacScan) },
        )

        Screen.MacScan -> MacScanRoute(
            // Back to "Add a device", which says who just joined. (Taking both screens off at once
            // left the window blank: the screen switcher only slides one screen away at a time.)
            onDone = { backStack.remove(screen) },
            onBack = { backStack.remove(screen) },
        )

        is Screen.GardenDevice -> DevicePageRoute(
            id = screen.id,
            devices = devices,
            onBack = { backStack.remove(screen) },
            onEarbudsPage = { macAddress ->
                earbudsPage(macAddress)?.let { page ->
                    navigate(page)
                    backStack.remove(screen)
                }
            },
            onLeft = { restartAt(Screen.Welcome) },
            onClipboardSetup = { navigate(Screen.ClipboardSetup(inSetup = false)) },
        )

        is Screen.PixelBudsScreen -> {
            val device = devices[screen.macAddress] as? me.kavishdevar.librepods.core.devices.PixelBudsDevice ?: return
            me.kavishdevar.librepods.presentation.screens.pixelbuds.PixelBudsScreen(
                device = device,
                navigateBack = navigateBack
            )
        }

        is Screen.AppleScreen -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )

            val left = stringResource(R.string.left)
            val right = stringResource(R.string.right)

            AppleSettingsRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
                navigateToRename = { navigate(Screen.Rename(screen.macAddress)) },
                navigateToHearingProtection = { navigate(Screen.HearingProtection(screen.macAddress)) },
                navigateToHearingAid = { navigate(Screen.HearingAid(screen.macAddress)) },
                navigateToLeftLongPress = { navigate(Screen.LongPress(screen.macAddress, left)) },
                navigateToRightLongPress = { navigate(Screen.LongPress(screen.macAddress, right)) },
                navigateToStemPress = { type -> navigate(Screen.StemPress(screen.macAddress, type.name)) },
                navigateToPurchase = ::navigateToPurchase,
                navigateToEqualizer = { navigate(Screen.Equalizer(screen.macAddress)) },
                navigateToHeadTracking = { navigate(Screen.HeadTracking(screen.macAddress)) },
                navigateToAccessibility = { navigate(Screen.Accessibility(screen.macAddress)) },
                navigateToVersion = { navigate(Screen.VersionInfo(screen.macAddress)) },
                navigateToCallControlScreen = { navigate(Screen.CallControl(screen.macAddress, it)) },
                navigateToMicrophoneSettings = { navigate(Screen.MicrophoneSettings(screen.macAddress)) },
                navigateToRecordingScreen = { navigate(Screen.Recording(screen.macAddress)) },
                navigateToHeartRateScreen = { navigate(Screen.HeartRate(screen.macAddress)) },
                navigateToDebugScreen = { navigate(Screen.Debug(screen.macAddress)) },
                navigateToOverlaySettings = { navigate(Screen.OverlaySettings(screen.macAddress)) },
                navigateToProxConnectSettings = { navigate(Screen.ProxConnectSettings(screen.macAddress)) }
            )
        }

        is Screen.Rename -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            RenameScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
            )
        }

        Screen.AppSettings -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)

            AppSettingsScreen(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack,
                navigateToPurchase = ::navigateToPurchase,
                navigateToOpenSourceLicenses = { navigate(Screen.OpenSourceLicenses) },
                navigateToReleaseNotesScreen = { navigate(Screen.ReleaseNotes) },
                navigateToBleSettingsScreen = { navigate(Screen.BLESettings) },
                navigateToAppAppearanceScreen = { navigate(Screen.AppAppearance) },
                navigateToAppAccessibilityScreen = { navigate(Screen.AppAccessibilitySettings) },
                navigateToIslandSettingsScreen = { navigate(Screen.IslandSettings) },
                navigateToProxCardSizeAndPosition = { navigate(Screen.ProxCardSizeAndPosition) },
                navigateToProxCardCustomize = { navigate(Screen.ProxCardCustomize) }
            )
        }

        is Screen.HeadTracking -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            HeadTrackingScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
                navigateToPurchase = ::navigateToPurchase
            )
        }

        is Screen.Accessibility -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )

            AccessibilitySettingsScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
                navigateToPurchase = ::navigateToPurchase,
                navigateToTransparencyCustomization = {
                    navigate(Screen.TransparencyCustomization(screen.macAddress))
                }
            )
        }

        is Screen.TransparencyCustomization -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            TransparencySettingsScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
            )
        }

        is Screen.HearingAid -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )

            HearingAidScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
                navigateToHearingAidAdjustments = { navigate(Screen.HearingAidAdjustments(screen.macAddress)) },
                navigateToHearingTest = { navigate(Screen.UpdateHearingTest(screen.macAddress)) }
            )
        }

        is Screen.HearingAidAdjustments -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            HearingAidAdjustmentsScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
            )
        }

        Screen.OpenSourceLicenses -> OpenSourceLicensesScreen(navigateBack)

        is Screen.UpdateHearingTest -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            UpdateHearingTestRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
            )
        }

        is Screen.VersionInfo -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            VersionScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack
            )
        }

        is Screen.HearingProtection -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            HearingProtectionScreen(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
                navigateToPurchase = ::navigateToPurchase
            )
        }

        is Screen.Equalizer -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            EqualizerRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack
            )
        }

        is Screen.StemPress -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            StemPressScreen(
                viewModel = appleViewModel,
                pressType = StemPressType.valueOf(screen.press),
                navigateBack = navigateBack
            )
        }

        is Screen.LongPress -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            LongPress(
                viewModel = appleViewModel,
                name = screen.bud,
                navigateBack = navigateBack,
                navigateToPurchase = ::navigateToPurchase
            )
        }

        is Screen.CallControl -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            CallControlScreen(
                viewModel = appleViewModel,
                action = screen.action,
                navigateBack = navigateBack,
                onCallControlValueChanged = { flipped ->
                    device.setControlCommand(
                        ControlCommandIdentifier.CALL_MANAGEMENT_CONFIG,
                        if (flipped) byteArrayOf(0x00, 0x02) else byteArrayOf(0x00, 0x03)
                    )
                }
            )
        }

        is Screen.MicrophoneSettings -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            MicrophoneSettingsRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack
            )
        }

        is Screen.ReleaseNotes -> {
            ReleaseNotesScreen(
                updates = updates,
                releaseNotesShown = {
                    if (showReleaseNotes) {
                        navigate(Screen.Garden)
                        backStack.remove(screen)
                        updatesShown()
                    } else {
                        backStack.removeAt(backStack.lastIndex)
                    }
                }
            )
        }

        is Screen.Recording -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            RecordingScreenRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack
            )
        }

        is Screen.Debug -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            DebugRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack
            )
        }

        is Screen.BLESettings -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            BLESettingsScreenRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        is Screen.HeartRate -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            HeartRateRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.AppAccessibilitySettings -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            AppAccessibilitySettingsRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.AppAppearance -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            AppAppearanceSettingsRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack,
                navigateToAppColorSettingsScreen = { navigate(Screen.AppColorSettings) },
                navigateToHazeSettingsScreen = { navigate(Screen.HazeSettings) }
            )
        }

        Screen.IslandSettings -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            IslandSettingsRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack,

                navigateToExpandedSizeAndPosition = { navigate(Screen.IslandExpandedSizeAndPosition) },
                navigateToCompactSizeAndPosition = { navigate(Screen.IslandCompactSizeAndPosition) },
                navigateToExpandedCustomize = { navigate(Screen.IslandExpandedCustomize) },
                navigateToCompactCustomize = { navigate(Screen.IslandCompactCustomize) }
            )
        }

        Screen.IslandCompactCustomize -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            IslandCompactCustomizeRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.IslandCompactSizeAndPosition -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            IslandCompactSizeAndPositionRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.IslandExpandedSizeAndPosition -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            IslandExpandedSizeAndPositionRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.IslandExpandedCustomize -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            IslandExpandedCustomizeRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.AppColorSettings -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            AppColorSettingsRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.HazeSettings -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            HazeSettingsRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.ProxCardSizeAndPosition -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            ProximityCardSizeAndPositionRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        Screen.ProxCardCustomize -> {
            val factory = viewModelFactory {
                initializer { AppSettingsViewModel(appDataRepository = appDataRepository) }
            }
            val appSettingsViewModel: AppSettingsViewModel = viewModel(factory = factory)
            ProximityCardCustomizeRoute(
                viewModel = appSettingsViewModel,
                navigateBack = navigateBack
            )
        }

        is Screen.OverlaySettings -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            OverlaySettingsRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
                navigateToAppSettings = { navigate(Screen.AppSettings) }
            )
        }

        is Screen.ProxConnectSettings -> {
            val device = devices[screen.macAddress] as? AppleDevice ?: return
            val factory = createAppleViewModelFactory(device, appDataRepository, recordingRepository, heartRateRepository)
            val appleViewModel: AppleViewModel = viewModel(
                key = "${screen.macAddress.value}:${device.connectionNumber}",
                factory = factory
            )
            ProxConnectSettingsRoute(
                viewModel = appleViewModel,
                navigateBack = navigateBack,
            )
        }
    }
}
