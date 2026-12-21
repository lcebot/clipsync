package io.github.lcebot.clipsync.ui.common

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.AnimationVector2D
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.VectorizedAnimationSpec
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.toSize
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * An AnimatedContent transition that fades the old content out and the new in on [fade] while the
 * container springs to the new content's size on [resize]. [CrossfadeLabel] suits a label better,
 * as this spring may take the container below the new content's size for a moment.
 *
 * The container is left unclipped, so content keeps its edges while the spring undershoots a smaller
 * size on its way there.
 */
internal fun crossfadeResizing(fade: FiniteAnimationSpec<Float>, resize: FiniteAnimationSpec<IntSize>): ContentTransform =
    ContentTransform(fadeIn(fade), fadeOut(fade), sizeTransform = SizeTransform(clip = false) { _, _ -> resize })

/**
 * A label that fades from one [targetState] to the next on [fade] while its container springs to the
 * new label's size on [resize], through [animateSize], so it never goes below the size of the label
 * it holds, which would cut that label off. Both labels sit at [alignment] in the container as it
 * resizes, so neither moves inside it.
 */
@Composable
internal fun <S> CrossfadeLabel(
    targetState: S,
    modifier: Modifier = Modifier,
    fade: FiniteAnimationSpec<Float> = MaterialTheme.motionScheme.fastEffectsSpec(),
    resize: FiniteAnimationSpec<Size> = MaterialTheme.motionScheme.fastSpatialSpec(),
    alignment: Alignment = Alignment.Center,
    label: String = "label",
    content: @Composable (S) -> Unit,
) {
    AnimatedContent(
        targetState = targetState,
        modifier = modifier.animateSize(resize, alignment),
        transitionSpec = { (fadeIn(fade) togetherWith fadeOut(fade)) using null },
        contentAlignment = alignment,
        label = label,
    ) { shown ->
        content(shown)
    }
}

/**
 * Reports the size of what it holds as it changes on [spec], which may be one of the theme's
 * spatial springs, while what it holds is measured and drawn at its own size from the start.
 *
 * A spring overshoots: growing, it runs past the new size and back, and shrinking, below it and
 * back. Running past is the spring's bounce, but below the size of what it holds would cut that
 * off, or let what follows overlap it, for a moment. So the size never goes below the new one once
 * it has got there, nor at all on the way down; growing, it bounces only outward.
 *
 * Unlike animateContentSize, it does not clip what it holds: a [clipToBounds][androidx.compose.ui.draw.clipToBounds]
 * before it hides what has not yet been reached while growing, where that is wanted. What it holds
 * sits at [alignment] within the size reported, so content centred in a container stays centred
 * while the container takes its new size.
 *
 * The size follows each new one through a [SizeSpring], from where it has got to and as fast as
 * it moves, so a size that changes again on the way moves on in its next frame rather than holding
 * for one while a new animation starts. It moves in fractions of a pixel and is rounded only where it is
 * reported.
 *
 * In a lookahead scope it reports the new size at once to the lookahead pass and moves toward it in
 * the pass after, as the scope's own animations do, so it moves together with parts inside that
 * animate their bounds.
 */
internal fun Modifier.animateSize(spec: FiniteAnimationSpec<Size>, alignment: Alignment = Alignment.TopStart): Modifier =
    this.then(SizeAnimationElement(spec, alignment))

private class SizeAnimationElement(
    val spec: FiniteAnimationSpec<Size>,
    val alignment: Alignment,
) : ModifierNodeElement<SizeAnimationNode>() {
    override fun create() = SizeAnimationNode(spec, alignment)

    override fun update(node: SizeAnimationNode) {
        node.spec = spec
        node.alignment = alignment
    }

    override fun equals(other: Any?) = other is SizeAnimationElement && other.spec == spec && other.alignment == alignment

    override fun hashCode() = 31 * spec.hashCode() + alignment.hashCode()
}

private class SizeAnimationNode(
    var spec: FiniteAnimationSpec<Size>,
    var alignment: Alignment,
) : Modifier.Node(), LayoutModifierNode {
    private var size: SizeSpring? = null
    private var target = IntSize.Zero
    private var following: Job? = null

    /** The size the last lookahead pass measured, when the node is in a lookahead scope. */
    private var lookahead: IntSize? = null

    // Whether the size has reached the target in each direction, from where on it stays at least as large.
    private var widthReached = true
    private var heightReached = true

    // Detaching ends the spring wherever it has got to, and a node reattached, or reused under the
    // same key from a lazy list's pool, finds its target unchanged and would never move on from
    // there. So it lets go of all it knew and starts again at the size of what it holds next.
    override fun onReset() = forget()

    override fun onDetach() = forget()

    private fun forget() {
        following?.cancel()
        following = null
        size = null
        target = IntSize.Zero
        lookahead = null
        widthReached = true
        heightReached = true
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints)
        val measured = IntSize(placeable.width, placeable.height)
        // In a lookahead scope the goal is the size the lookahead finds, where what it holds stands
        // as it will end. The pass after it measures what it holds on its way there, at sizes that
        // change on every frame and would start the size over on each.
        if (isLookingAhead) {
            lookahead = measured
            return layout(measured.width, measured.height) { placeable.place(0, 0) }
        }
        val goal = lookahead ?: measured
        val shown = size ?: SizeSpring(goal.toSize()).also {
            size = it
            target = goal
        }
        if (goal != target) {
            val from = shown.value.rounded()
            target = goal
            widthReached = from.width >= goal.width
            heightReached = from.height >= goal.height
            following?.cancel()
            following = coroutineScope.launch { shown.follow(goal.toSize(), spec) }
        }
        val now = shown.value.rounded()
        if (now.width >= target.width) widthReached = true
        if (now.height >= target.height) heightReached = true
        val width = if (widthReached) max(now.width, target.width) else now.width
        val height = if (heightReached) max(now.height, target.height) else now.height
        val shownWidth = constraints.constrainWidth(width)
        val shownHeight = constraints.constrainHeight(height)
        return layout(shownWidth, shownHeight) {
            placeable.place(alignment.align(measured, IntSize(shownWidth, shownHeight), layoutDirection))
        }
    }
}

/** On whole pixels, and never below none, since a spring shrinking a size to nothing runs past it. */
private fun Size.rounded() = IntSize(width.roundToInt().coerceAtLeast(0), height.roundToInt().coerceAtLeast(0))

/**
 * A size that springs to each new target from wherever it has got to, with the velocity it has.
 *
 * The spring is stepped one frame at a time rather than started anew on each target: a size that
 * changes on every frame would restart an animation on every frame, and an animation started anew
 * never leaves its first frame, which only records when it began. A follow cancelled for a new
 * target leaves the spring and its velocity in place, so the next one carries on from them. Each
 * step covers the time [FrameSteps] gives it, so a follow moves the size on in its first frame as in
 * every later one.
 *
 * [value] is snapshot state, so a layout that reads it is measured again as it moves.
 */
private class SizeSpring(start: Size) {
    var value by mutableStateOf(start)
        private set

    private var source: AnimationSpec<Size>? = null
    private var spring: VectorizedAnimationSpec<AnimationVector2D>? = null
    private var velocity = AnimationVector2D(0f, 0f)
    private val frames = FrameSteps()

    /** Moves to [target] through [spec], frame by frame until it arrives. */
    suspend fun follow(target: Size, spec: AnimationSpec<Size>) {
        if (spring == null && value == target) return
        if (spec != source) {
            source = spec
            spring = spec.vectorize(Size.VectorConverter)
        }
        while (step(target, withFrameNanos { it })) {
            // Each step has waited for its frame.
        }
    }

    /**
     * Moves the size on by the frame at [now] toward [target], and says whether it is still on its
     * way. Once it arrives the spring ends, at rest.
     */
    private fun step(target: Size, now: Long): Boolean {
        val running = spring ?: run {
            value = target
            return false
        }
        val elapsed = frames.elapsed(now)
        if (elapsed == 0L) return true
        if (frames.resumed) velocity = AnimationVector2D(0f, 0f)
        val from = AnimationVector2D(value.width, value.height)
        val to = AnimationVector2D(target.width, target.height)
        if (running.getDurationNanos(from, to, velocity) <= elapsed) {
            source = null
            spring = null
            velocity = AnimationVector2D(0f, 0f)
            frames.restart()
            value = target
            return false
        }
        val next = running.getValueFromNanos(elapsed, from, to, velocity)
        // The spec hands back vectors it fills again on its next call, so both are read out at once.
        val speed = running.getVelocityFromNanos(elapsed, from, to, velocity)
        velocity = AnimationVector2D(speed.v1, speed.v2)
        value = Size(next.v1, next.v2)
        return true
    }
}

/**
 * Frames further apart than this mean the following was paused in between, as while the page is
 * hidden, rather than that a frame or two was dropped. Material's springs run on time, so a dropped
 * frame is stepped over in full, which keeps the motion at its pace; a pause is not, since stepping
 * over all of it would land the value on its target at once.
 */
private const val PAUSE_NANOS = 100_000_000L

/** How long a frame is taken to last until two frames in a row have shown how long: a frame at 60 Hz. */
private const val FIRST_FRAME_NANOS = 16_666_667L

/**
 * How much longer than the frame length kept a gap may be and still be taken for a frame. A longer
 * gap is a hitch, which is stepped over in full but says nothing about how long frames last, so
 * the next first step does not cover the hitch again.
 */
private const val FRAME_GAP_FACTOR = 2

/**
 * The time each frame steps a [SizeSpring] by. A frame steps the time since the frame before it,
 * and the first one, with no frame before it, a frame's length, so the motion moves on in its first
 * frame as in every later one. A gap longer than [PAUSE_NANOS] was a pause, which steps only a
 * frame's length as well.
 */
private class FrameSteps {
    private var lastFrame = 0L
    private var frameNanos = FIRST_FRAME_NANOS

    /** Whether the frame last stepped came after a pause, across which the motion's speed does not hold. */
    var resumed = false
        private set

    /** The next frame steps a frame's length, as the first does. */
    fun restart() {
        lastFrame = 0L
    }

    /** How long the frame at [now] steps, in nanoseconds, or 0 for a frame already stepped. */
    fun elapsed(now: Long): Long {
        val gap = now - lastFrame
        resumed = false
        val elapsed = when {
            lastFrame == 0L -> frameNanos
            gap <= 0L -> return 0L
            gap > PAUSE_NANOS -> {
                resumed = true
                frameNanos
            }
            else -> gap.also { if (it <= FRAME_GAP_FACTOR * frameNanos) frameNanos = it }
        }
        lastFrame = now
        return elapsed
    }
}
