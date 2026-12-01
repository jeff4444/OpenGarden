package me.kavishdevar.librepods.presentation.components.pixelbuds

import android.content.Context
import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import dev.opengarden.ui.BudsColour
import dev.opengarden.ui.BudsPart
import dev.opengarden.ui.BudsPicture
import dev.opengarden.ui.Palette
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.PixelBudsMetadata

/**
 * Pixel Buds pictures: OpenGarden's own drawings (dev.opengarden.ui's BudsDrawings), in the
 * colour the buds report (their colour code, the same mapping Google's app uses), so the earbuds
 * screens, the case card and the island show the same buds as the garden. Never the AirPods art.
 */
object PixelBudsArt {
    fun colour(metadata: PixelBudsMetadata): BudsColour = BudsColour.of(metadata.sku)

    /** The pair, each bud and the case, drawn for a light or a dark ground ([colors]). */
    fun buds(metadata: PixelBudsMetadata, colors: Palette): Painter = BudsPicture(BudsPart.PAIR, colour(metadata), colors)
    fun case(metadata: PixelBudsMetadata, colors: Palette): Painter = BudsPicture(BudsPart.CASE, colour(metadata), colors)
    fun leftBud(metadata: PixelBudsMetadata, colors: Palette): Painter = BudsPicture(BudsPart.LEFT, colour(metadata), colors)
    fun rightBud(metadata: PixelBudsMetadata, colors: Palette): Painter = BudsPicture(BudsPart.RIGHT, colour(metadata), colors)

    /** The drawings' colours for the screen they're on: after dark when its surface is dark. */
    @Composable
    fun colors(): Palette = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) Palette.Dark else Palette.Light

    /** The same for a window drawn outside the app's screens (the card, the island): by the system's own night mode. */
    fun colors(context: Context): Palette {
        val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        return if (night) Palette.Dark else Palette.Light
    }

    // Monochrome symbols, drawn for OpenGarden: the buds, for notifications and the island, and the case.
    val icon: Int = R.drawable.ic_pixel_buds
    val caseIcon: Int = R.drawable.ic_pixel_buds_case
}
