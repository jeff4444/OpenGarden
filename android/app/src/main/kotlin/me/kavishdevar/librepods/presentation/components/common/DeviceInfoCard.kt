package me.kavishdevar.librepods.presentation.components.common

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem

@Composable
fun DeviceInfoCard() {
    StyledList(title = stringResource(R.string.device_info)) {
        styledListItem(
            contentText = stringResource(R.string.manufacturer),
            supportingText = Build.MANUFACTURER,
            enabled = false
        )

        styledListItem(
            contentText = stringResource(R.string.model_number),
            supportingText = Build.MODEL,
            enabled = false
        )

        styledListItem(
            contentText = stringResource(R.string.build_id),
            supportingText = Build.DISPLAY,
            enabled = false
        )

        styledListItem(
            contentText = stringResource(R.string.version),
            supportingText = "${Build.ID} (${Build.VERSION.SDK_INT_FULL})",
            enabled = false
        )
    }
}
