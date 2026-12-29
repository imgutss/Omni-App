package com.v2ray.ang.ui.mobile.compose

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Original layered SVG geometry, gradients and drop-shadow extracted from the HTML's final IC array.
 * The artwork is pre-rasterized at 4x, not substituted with a flat Material icon.
 * Canvas adds the original theme-colored halo; asset decoding never blocks the UI thread.
 */
@Composable
internal fun OmniReferenceIcon(artwork: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val appearance = LocalOmniAppearance.current
    val skin = appearance.skin
    val bitmap by produceState<ImageBitmap?>(null, artwork, skin.id) {
        value = withContext(Dispatchers.IO) {
            // The Firefox fox is Mozilla's own symbol: one shared transparent
            // file for every skin, never recolored per theme.
            val path = if (artwork == "firefox") {
                "omni-reference/icons/firefox.png"
            } else {
                "omni-reference/icons/${skin.id}/$artwork.png"
            }
            context.assets.open(path).use {
                requireNotNull(BitmapFactory.decodeStream(it)) { "Invalid reference icon: $artwork" }.asImageBitmap()
            }
        }
    }
    val dark = LocalDarkTheme.current
    Canvas(modifier.size(64.dp)) {
        if (appearance.effects != OmniEffects.OFF) {
            val radius = size.minDimension * .5625f
            drawCircle(Brush.radialGradient(listOf(skin.accent.copy(alpha = .34f), Color.Transparent), center, radius), radius)
        }
        bitmap?.let { image ->
            if (artwork == "firefox") {
                // The fox ships as a bare full-bleed symbol while every other menu
                // glyph sits inside its artwork with margin, so it looked larger
                // and frameless beside them. Give it the same rounded-square
                // tile the menu panels use (26dp radius on a ~110dp panel) and
                // inset the fox to the glyph size of the other icons.
                drawFramedFirefox(image, skin, dark)
            } else {
                val paddingX = size.width / 8f
                val paddingY = size.height / 8f
                drawImage(image, dstOffset = IntOffset(-paddingX.roundToInt(), -paddingY.roundToInt()), dstSize = IntSize((size.width + paddingX * 2).roundToInt(), (size.height + paddingY * 2).roundToInt()))
            }
        }
    }
}

/**
 * Mozilla's fox inside the menu's rounded-square tile: same corner radius
 * proportion as the drawer panels, a skin-tinted gradient fill and border
 * like [com.v2ray.ang.ui.mobile.main.component.MainDrawerContent]'s panels,
 * and the fox inset so its visual size matches the other menu glyphs
 * (which occupy roughly four fifths of their canvas) instead of bleeding
 * past the frame. The fox itself is never recolored.
 */
private fun DrawScope.drawFramedFirefox(image: ImageBitmap, skin: OmniSkin, dark: Boolean) {
    val side = size.minDimension
    val tileInset = side * .04f
    val tileSize = side - tileInset * 2
    val tileTopLeft = Offset(
        (size.width - tileSize) / 2f,
        (size.height - tileSize) / 2f,
    )
    val corner = CornerRadius(tileSize * .24f)
    val base = if (dark) skin.referencePalette.surface else Color.White
    drawRoundRect(
        brush = Brush.linearGradient(
            0f to skin.accent.copy(alpha = if (dark) .30f else .22f),
            .62f to base.copy(alpha = if (dark) .92f else .96f),
            1f to base.copy(alpha = if (dark) .92f else .96f),
            start = tileTopLeft,
            end = Offset(tileTopLeft.x + tileSize, tileTopLeft.y + tileSize),
        ),
        topLeft = tileTopLeft,
        size = Size(tileSize, tileSize),
        cornerRadius = corner,
    )
    drawRoundRect(
        color = skin.accent.copy(alpha = if (dark) .42f else .35f),
        topLeft = tileTopLeft,
        size = Size(tileSize, tileSize),
        cornerRadius = corner,
        style = Stroke(width = (side * .016f).coerceAtLeast(1f)),
    )
    // Fox inset: the symbol fills ~94% of its file, so drawing the file at
    // 84% of the tile puts the fox itself at ~79% — the other glyphs' size.
    val foxSize = tileSize * .84f
    drawImage(
        image,
        dstOffset = IntOffset(
            ((size.width - foxSize) / 2f).roundToInt(),
            ((size.height - foxSize) / 2f).roundToInt(),
        ),
        dstSize = IntSize(foxSize.roundToInt(), foxSize.roundToInt()),
    )
}

/**
 * Mozilla's Firefox symbol in the same rounded-square tile as the mobile
 * menu, no tint, for the TV drawer and beside the Firefox section title.
 * Same single asset file the mobile drawer uses through [OmniReferenceIcon],
 * framed the same way so it is one family with the other icons everywhere.
 */
@androidx.compose.runtime.Composable
fun FirefoxLogoImage(modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val skin = LocalOmniAppearance.current.skin
    val dark = LocalDarkTheme.current
    val bitmap by produceState<ImageBitmap?>(null) {
        value = withContext(Dispatchers.IO) {
            context.assets.open("omni-reference/icons/firefox.png").use {
                requireNotNull(BitmapFactory.decodeStream(it)) { "Invalid Firefox logo" }.asImageBitmap()
            }
        }
    }
    Canvas(modifier.size(28.dp)) {
        bitmap?.let { image -> drawFramedFirefox(image, skin, dark) }
    }
}
