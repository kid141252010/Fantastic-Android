package io.github.kid141252010.fantastic.lyrics

import android.graphics.RenderEffect
import android.graphics.Shader
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt

/** Distances are document ordinals; radii deliberately stay in physical pixels. */
internal object LyricBlur {
    const val MAX_RADIUS = 32

    fun radius(distance: Int): Float = when {
        distance <= -3 -> 22f
        distance == -2 -> 17f
        distance == -1 -> 13f
        distance == 0 -> 0f
        distance == 1 -> 8f
        distance == 2 -> 13f
        distance == 3 -> 17f
        else -> 22f
    }

    fun offset(radius: Float, offsetPx: Int): Float =
        if (radius <= 0f) 0f else (radius + offsetPx).coerceIn(0f, MAX_RADIUS.toFloat())
}

/** Owned by a logical row, not its recycled View. Equal targets never restart the transition. */
internal class LyricBlurTransition {
    var initialized = false
        private set
    private var start = 0f
    private var target = 0f
    private var startedAt = 0L

    fun retarget(value: Float, now: Long, snap: Boolean) {
        if (!initialized || snap) {
            initialized = true
            start = value
            target = value
            startedAt = now
        } else if (target != value) {
            start = valueAt(now)
            target = value
            startedAt = now
        }
    }

    private fun valueAt(now: Long): Float = start + (target - start) *
        LyricMotion.fraction(now - startedAt, LyricMotion.blurTransitionMs)

    fun radius(now: Long): Int = valueAt(now).roundToInt().coerceIn(0, LyricBlur.MAX_RADIUS)

    fun running(now: Long): Boolean = initialized && start != target &&
        now - startedAt < LyricMotion.blurTransitionMs

    fun reset() { initialized = false }
}

/** One bounded cache per lyric surface; no effect construction in settled animation frames. */
@RequiresApi(31)
internal class LyricBlurEffects {
    private val effects = arrayOfNulls<RenderEffect>(LyricBlur.MAX_RADIUS + 1)

    fun effect(radius: Int): RenderEffect? {
        if (radius == 0) return null
        return effects[radius] ?: RenderEffect.createBlurEffect(
            radius.toFloat(), radius.toFloat(), Shader.TileMode.DECAL,
        ).also { effects[radius] = it }
    }
}
