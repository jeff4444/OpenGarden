package me.kavishdevar.librepods.presentation.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSerializable
import androidx.compose.ui.platform.LocalContext
import androidx.navigation3.runtime.NavBackStack
import kotlinx.serialization.serializer
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.devices.Device

@Composable
fun rememberScreenNavBackStack(vararg elements: Screen): NavBackStack<Screen> {
    return rememberSerializable(serializer = serializer()) {
        NavBackStack(*elements)
    }
}

@Composable
fun NavigationRoot(
    showReleaseNotes: Boolean = false,
    updatesShown: () -> Unit = {},
    showOnboarding: Boolean = false,
    onboardingComplete: () -> Unit = {},
    devicesState: State<Map<MacAddress, Device<*, *, *>>>
) {
    val garden = (LocalContext.current.applicationContext as LibrePodsApplication).garden
    val gardenState by garden.state.collectAsState()
    // The saved garden is read off the main thread; it takes a moment the first time.
    val inGarden = gardenState.inGarden ?: return

    val backStack = rememberScreenNavBackStack(
        when {
            !inGarden -> Screen.Welcome
            showOnboarding -> Screen.Allow(joined = false)
            else -> Screen.Garden
        }
    )

    // Another device can take this phone out of the garden while the app is open.
    LaunchedEffect(inGarden) {
        if (!inGarden && Screen.Welcome !in backStack) {
            backStack.add(Screen.Welcome)
            backStack.removeAll { it != Screen.Welcome }
        }
    }

    AppNavGraph(
        backStack = backStack,
        devicesState = devicesState,
        showReleaseNotes = showReleaseNotes,
        updatesShown = updatesShown,
        onboardingComplete = onboardingComplete,
    )
}
