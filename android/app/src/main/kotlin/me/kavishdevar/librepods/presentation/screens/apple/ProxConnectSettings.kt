/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.StyledToggle
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel

@Composable
fun ProxConnectSettingsRoute(
    viewModel: AppleViewModel,
    navigateBack: (() -> Unit)?,
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    ProxConnectSettingsScreen(
        navigateBack = navigateBack,
        alwaysConnectWhenAccessoryDisconnected = uiState.settings.alwaysConnectWhenAccessoryDisconnected,
        onAlwaysConnectWhenAccessoryDisconnectedChanged = { enabled -> viewModel.updateSettings { it.copy(alwaysConnectWhenAccessoryDisconnected = enabled) } },
        comeWhenPlaying = uiState.settings.connectOnMediaWhenAccessoryIdle,
        onComeWhenPlayingChanged = { enabled -> viewModel.updateSettings { it.copy(connectOnMediaWhenAccessoryIdle = enabled) } },
        takeWhenOtherPlaying = uiState.settings.takeWhenOtherPlaying,
        onTakeWhenOtherPlayingChanged = { enabled -> viewModel.updateSettings { it.copy(takeWhenOtherPlaying = enabled) } },
        followDeviceInUse = uiState.settings.followDeviceInUse,
        onFollowDeviceInUseChanged = { enabled -> viewModel.updateSettings { it.copy(followDeviceInUse = enabled) } },
        onShareHandoffLog = { dev.opengarden.app.HandoffLogShare.share(context) },
    )
}

/**
 * How these AirPods move between the person's devices. The three hand-off choices are the same
 * three, in the same words, as on the Mac; the rules behind them are the garden's.
 */
@Composable
fun ProxConnectSettingsScreen(
    navigateBack: (() -> Unit)?,

    alwaysConnectWhenAccessoryDisconnected: Boolean,
    onAlwaysConnectWhenAccessoryDisconnectedChanged: (Boolean) -> Unit,

    comeWhenPlaying: Boolean = true,
    onComeWhenPlayingChanged: (Boolean) -> Unit = {},
    takeWhenOtherPlaying: Boolean = true,
    onTakeWhenOtherPlayingChanged: (Boolean) -> Unit = {},
    followDeviceInUse: Boolean = false,
    onFollowDeviceInUseChanged: (Boolean) -> Unit = {},
    onShareHandoffLog: () -> Unit = {},
) {
    val scrollState = rememberScrollState()

    StyledScaffold(
        title = stringResource(R.string.prox_connect_settings),
        navigateBack = navigateBack
    ) { topPadding, bottomPadding ->
        Column(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Spacer(modifier = Modifier.height(topPadding))

            StyledToggle(
                label = stringResource(R.string.always_connect_when_disconnected),
                description = stringResource(R.string.always_connect_when_disconnected_description),
                checked = alwaysConnectWhenAccessoryDisconnected,
                onCheckedChange = onAlwaysConnectWhenAccessoryDisconnectedChanged
            )

            StyledToggle(
                label = "Come here when something plays",
                description = "Music or a video you start on this phone brings them over, and so does a call. " +
                    "A call on another device is never interrupted.",
                checked = comeWhenPlaying,
                onCheckedChange = onComeWhenPlayingChanged
            )

            StyledToggle(
                label = "Even from a device that is playing",
                description = "The newest thing you play wins; a short sound never does.",
                checked = takeWhenOtherPlaying,
                onCheckedChange = onTakeWhenOtherPlayingChanged
            )

            StyledToggle(
                label = "Follow the device I’m using",
                description = "With nothing playing, they go where you are: to this phone when you unlock it " +
                    "and your other device isn’t being used, so pressing play is instant.",
                checked = followDeviceInUse,
                onCheckedChange = onFollowDeviceInUseChanged
            )

            // A release build's files can't be read over adb: this is how the hand-off log gets off
            // the phone when the AirPods went somewhere they shouldn't.
            StyledButton(
                modifier = Modifier.fillMaxWidth(),
                onClick = onShareHandoffLog,
            ) {
                Text(text = "Share hand-off log", style = MaterialTheme.typography.labelMedium)
            }
            Text(
                text = "What hand-off did with your AirPods, and why: where they went, and what it put right. " +
                    "No names or contents are in it.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 8.dp),
            )

            Spacer(modifier = Modifier.height(bottomPadding))
        }
    }
}
