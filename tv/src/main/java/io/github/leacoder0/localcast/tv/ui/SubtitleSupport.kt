package io.github.leacoder0.localcast.tv.ui

import android.content.Context
import android.graphics.Color
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import io.github.leacoder0.localcast.tv.data.SubBackground
import io.github.leacoder0.localcast.tv.data.SubtitleStyle

/** Height of the player's bottom control bar as a fraction of the screen (PlayerOverlay). */
private const val CONTROLS_FRACTION = 0.27f

/** Subtitle sync offset, read on the playback thread. Positive = subtitles appear later. */
internal class SubtitleClock {
    @Volatile var delayUs: Long = 0
}

/**
 * Feeds the text renderer a shifted clock, so every text track (embedded or sidecar) can be synced without
 * touching the files. The renderer reads cues ahead of playback, so both directions work.
 */
@OptIn(UnstableApi::class)
private class DelayedTextRenderer(renderer: Renderer, private val clock: SubtitleClock) : ForwardingRenderer(renderer) {
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) = super.render(positionUs - clock.delayUs, elapsedRealtimeUs)
}

@OptIn(UnstableApi::class)
internal class SubtitleRenderersFactory(context: Context, private val clock: SubtitleClock) : DefaultRenderersFactory(context) {
    override fun buildTextRenderers(
        context: Context,
        output: TextOutput,
        outputLooper: Looper,
        extensionRendererMode: Int,
        out: ArrayList<Renderer>,
    ) {
        val built = ArrayList<Renderer>()
        super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, built)
        built.mapTo(out) { DelayedTextRenderer(it, clock) }
    }
}

/**
 * The user's look wins over styling embedded in the file (ASS colours, SRT font tags); layout is kept.
 * [aboveControls]: the player controls are showing, so lift the text above their bar.
 */
@OptIn(UnstableApi::class)
internal fun SubtitleView.applyStyle(s: SubtitleStyle, aboveControls: Boolean = false) {
    setApplyEmbeddedStyles(false)
    setApplyEmbeddedFontSizes(false)
    setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * s.size.scale)
    setBottomPaddingFraction(if (aboveControls) maxOf(s.position.bottomFraction, CONTROLS_FRACTION) else s.position.bottomFraction)
    val outline = s.background == SubBackground.OUTLINE
    setStyle(
        CaptionStyleCompat(
            s.color.argb,
            Color.argb(s.background.boxAlpha, 0, 0, 0),
            Color.TRANSPARENT,
            if (outline) CaptionStyleCompat.EDGE_TYPE_OUTLINE else CaptionStyleCompat.EDGE_TYPE_NONE,
            Color.BLACK,
            null,
        ),
    )
}
