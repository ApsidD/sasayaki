package com.sasayaki.service.bubble

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.Dp
import androidx.core.content.edit
import androidx.core.graphics.Insets
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sasayaki.domain.model.Profile
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * BubbleOverlay owns the overlay windows: the bubble itself, the drag-to-remove target shown while
 * dragging, and the profile menu. The bubble docks to the nearest screen edge, anchored
 * by gravity on that side so it grows away from the edge as it expands. Dragged past an edge
 * it is stashed instead: only a sliver stays on screen, in every app, until it is tapped or
 * pulled back out.
 */
class BubbleOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val scope: CoroutineScope,
    private val uiState: StateFlow<BubbleUiState>,
    private val levels: StateFlow<List<Float>>,
    private val profiles: StateFlow<List<Profile>>,
    private val appearance: StateFlow<BubbleAppearance>,
    private val scales: StateFlow<BubbleScales>,
    private val keepScreenOnWhileRecording: StateFlow<Boolean>,
    private val actions: BubbleActions,
    private val onSelectProfile: (Long) -> Unit,
    private val onRemove: () -> Unit
) {
    private enum class Side { START, END }

    private val density = context.resources.displayMetrics.density
    private val edgeMargin = (8 * density).roundToInt()
    private val removeRadius = 96 * density
    private val positions = context.getSharedPreferences(POSITION_PREFS, Context.MODE_PRIVATE)
    private val lifecycleOwner = OverlayLifecycleOwner()

    private var side by mutableStateOf(if (positions.getBoolean(KEY_START_SIDE, false)) Side.START else Side.END)
    private var bubbleRoot: DraggableOverlayLayout? = null
    private var bubbleShown = false
    private var stashed = positions.getBoolean(KEY_STASHED, false)

    // The edge the bubble rests at. `side` and the window gravity leave it while a drag or a
    // snap is under way; settle() brings them back.
    private var restSide = side
    private var dragging = false
    private val bubbleParams = overlayParams().apply {
        width = windowWidthPx(BubbleMode.IDLE)
        height = windowHeightPx(BubbleMode.IDLE)
        gravity = Gravity.TOP or side.gravity
        y = positions.getInt(KEY_Y, (screenHeight() * 0.4f).roundToInt())
    }

    private var targetView: ComposeView? = null
    private var targetArmed by mutableStateOf(false)
    private var menuView: ComposeView? = null
    private var menuTimeout: Job? = null
    private var menuClosedByOutsideTapAt = 0L
    private var dragStartX = 0
    private var dragStartY = 0
    private var snapAnimator: ValueAnimator? = null
    private var windowSizeJob: Job? = null

    // A tap on the bubble that closes the profile menu must not also start a recording.
    private val bubbleActions = BubbleActions(
        onStart = {
            when {
                // A tap on the stashed sliver brings the bubble back; it must not start recording.
                stashed -> unstash()

                SystemClock.uptimeMillis() - menuClosedByOutsideTapAt > OUTSIDE_TAP_GRACE_MS -> actions.onStart()
            }
        },
        onStop = actions.onStop,
        onCancel = actions.onCancel,
        onTogglePause = actions.onTogglePause,
        onCancelProcessing = actions.onCancelProcessing,
        onRetry = actions.onRetry,
        onDismissError = actions.onDismissError
    )

    fun create() {
        lifecycleOwner.start()
        val compose = composeView {
            val state by uiState.collectAsStateWithLifecycle()
            val levelState = levels.collectAsStateWithLifecycle()
            val bubbleScales by scales.collectAsStateWithLifecycle()
            val keepScreenOn by keepScreenOnWhileRecording.collectAsStateWithLifecycle()
            BubbleContent(
                state = state,
                levels = { levelState.value },
                actions = bubbleActions,
                onShowProfiles = ::showProfileMenu,
                alignment = if (side == Side.END) Alignment.CenterEnd else Alignment.CenterStart,
                scales = bubbleScales,
                keepScreenOnWhileRecording = keepScreenOn
            )
        }
        bubbleRoot = DraggableOverlayLayout(context, ::onDragStart, ::onDrag, ::onDragEnd).apply {
            lifecycleOwner.attachTo(this)
            addView(compose)
            // A size that arrives between addView and the first frame is not applied by
            // update(), which waits for the attach; apply it once attached.
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = update(v)
                override fun onViewDetachedFromWindow(v: View) = Unit
            })
            // Keeps the system back swipe from taking a drag that starts on the stashed sliver.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    v.systemGestureExclusionRects = listOf(Rect(0, 0, v.width, v.height))
                }
            }
        }
        windowSizeJob = scope.launch {
            combine(uiState.map { it.phase.mode }.distinctUntilChanged(), scales, ::Pair)
                .collectLatest { (mode, _) ->
                    val width = windowWidthPx(mode).coerceAtMost(screenWidth() - 2 * edgeMargin)
                    val height = windowHeightPx(mode)
                    if (mode != BubbleMode.IDLE) {
                        // A pill needs the whole window on screen, whatever the finger was doing.
                        abortDrag()
                        snapAnimator?.cancel()
                        setStashed(false)
                    }
                    if (stashed) {
                        // A stashed window must be exactly as wide as the bubble, or the sliver
                        // left on screen would show its empty margin instead.
                        applyWindowSize(width, height)
                        return@collectLatest
                    }
                    // Grow the window before the content morphs; shrink it only once the
                    // content has finished shrinking, so neither is ever clipped. The bubble and
                    // the controls are sized separately, so one dimension can grow while the
                    // other shrinks.
                    val shrinks = width < bubbleParams.width || height < bubbleParams.height
                    applyWindowSize(maxOf(width, bubbleParams.width), maxOf(height, bubbleParams.height))
                    if (shrinks) {
                        delay(SHRINK_DELAY_MS)
                        applyWindowSize(width, height)
                    }
                }
        }
    }

    private fun applyWindowSize(width: Int, height: Int) {
        bubbleParams.width = width
        bubbleParams.height = height
        val snap = snapAnimator
        when {
            // A drag owns the position until it ends, and settles then.
            dragging -> bubbleRoot?.let(::update)

            // A snap was aimed for the old size; cancelling it settles for the new one.
            snap?.isRunning == true -> snap.cancel()

            else -> settle()
        }
    }

    /** settle puts the window where it rests: at its edge, docked or stashed, for its current size. */
    private fun settle() {
        side = restSide
        bubbleParams.gravity = Gravity.TOP or restSide.gravity
        bubbleParams.x = restX()
        bubbleParams.y = clampY(bubbleParams.y, bubbleParams.height)
        bubbleRoot?.let(::update)
    }

    fun show() {
        val root = bubbleRoot ?: return
        if (bubbleShown) return
        settle()
        try {
            windowManager.addView(root, bubbleParams)
            bubbleShown = true
        } catch (e: RuntimeException) {
            Log.e(TAG, "Could not show the bubble", e)
        }
    }

    fun hide() {
        dismissProfileMenu()
        hideTarget()
        val root = bubbleRoot ?: return
        if (!bubbleShown) return
        abortDrag()
        snapAnimator?.cancel()
        removeSafely(root)
        bubbleShown = false
    }

    /** onDisplayChanged keeps a saved position on screen after rotation or a display change. */
    fun onDisplayChanged() {
        dismissProfileMenu()
        abortDrag()
        snapAnimator?.cancel()
        settle()
    }

    fun destroy() {
        snapAnimator?.cancel()
        windowSizeJob?.cancel()
        hide()
        lifecycleOwner.destroy()
        bubbleRoot = null
    }

    fun dismissProfileMenu() {
        menuTimeout?.cancel()
        menuView?.let(::removeSafely)
        menuView = null
    }

    private fun onDragStart() {
        snapAnimator?.cancel()
        dismissProfileMenu()
        val root = bubbleRoot ?: return
        dragging = true
        // Switch to start-anchored coordinates so the drag can move freely. The window's place
        // on screen is read back rather than computed: its size may be mid-change.
        val onScreen = IntArray(2).also(root::getLocationOnScreen)
        bubbleParams.x = onScreen[0]
        bubbleParams.gravity = Gravity.TOP or Gravity.START
        side = Side.START
        update(root)
        dragStartX = bubbleParams.x
        dragStartY = bubbleParams.y
        showTarget()
    }

    private fun onDrag(dx: Float, dy: Float) {
        val root = bubbleRoot ?: return
        if (!dragging) return
        bubbleParams.x = dragStartX + dx.roundToInt()
        bubbleParams.y = clampY(dragStartY + dy.roundToInt(), root.height)
        update(root)
        val armed = distanceToTarget(root) < removeRadius
        if (armed != targetArmed) {
            targetArmed = armed
            if (armed) root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }

    private fun onDragEnd() {
        val root = bubbleRoot ?: return
        if (!dragging) return // aborted: the rest of this gesture is ignored
        dragging = false
        val remove = targetArmed
        hideTarget()
        if (remove) {
            root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            settle()
            onRemove()
            return
        }
        // Where it will rest is decided and saved now, so an interrupted snap still ends there.
        val width = bubbleParams.width
        restSide = if (bubbleParams.x + width / 2 > screenWidth() / 2) Side.END else Side.START
        val idle = uiState.value.phase.mode == BubbleMode.IDLE
        stashed = idle && releasedPastEdge(bubbleParams.x, width, screenWidth(), navBarInset(Side.START), navBarInset(Side.END))
        positions.edit {
            putBoolean(KEY_START_SIDE, restSide == Side.START)
            putBoolean(KEY_STASHED, stashed)
            putInt(KEY_Y, bubbleParams.y)
        }
        // Still start-anchored: glide to where settle() will then pin it.
        val target = if (restSide == Side.END) screenWidth() - width - restX() else restX()
        animateX(target)
    }

    private fun abortDrag() {
        if (!dragging) return
        dragging = false
        hideTarget()
    }

    private fun unstash() {
        val root = bubbleRoot ?: return
        snapAnimator?.cancel() // settles, still stashed
        setStashed(false)
        root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        animateX(dockedX())
    }

    /** animateX glides the window to [target] in its current gravity, then settles it, also when cancelled. */
    private fun animateX(target: Int) {
        val root = bubbleRoot ?: return
        snapAnimator = ValueAnimator.ofInt(bubbleParams.x, target).apply {
            duration = SNAP_DURATION_MS
            interpolator = OvershootInterpolator(1.1f)
            addUpdateListener {
                bubbleParams.x = it.animatedValue as Int
                update(root)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (snapAnimator === animation) snapAnimator = null
                    settle()
                }
            })
            start()
        }
    }

    private fun setStashed(value: Boolean) {
        if (stashed == value) return
        stashed = value
        positions.edit { putBoolean(KEY_STASHED, value) }
    }

    /** restX is the gravity offset the bubble rests at: docked beside the edge, or stashed past it. */
    private fun restX(): Int = if (stashed) stashedVisiblePx() + navBarInset(restSide) - bubbleParams.width else dockedX()

    /**
     * navBarInset is what a navigation bar covers along [edge] (in landscape, with buttons). A
     * stashed bubble peeks out from behind it; a cutout is not counted, since nothing opaque
     * runs along that whole side.
     */
    private fun navBarInset(edge: Side): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0
        val insets = windowManager.currentWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
        return if (edge == Side.END) insets.right else insets.left
    }

    private fun stashedVisiblePx(): Int = (STASH_VISIBLE_DP * scales.value.bubble * density).roundToInt()

    private fun showTarget() {
        if (targetView != null) return
        val view = composeView { DismissTarget(armed = targetArmed) }
        lifecycleOwner.attachTo(view)
        // Overlays draw below the keyboard, which is usually open, so the target sits at the top.
        val params = overlayParams(touchable = false).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topInset() + (TARGET_OFFSET_DP * density).roundToInt()
        }
        try {
            windowManager.addView(view, params)
            targetView = view
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not show the remove target", e)
        }
    }

    private fun hideTarget() {
        targetArmed = false
        targetView?.let(::removeSafely)
        targetView = null
    }

    private fun distanceToTarget(root: View): Float {
        val bubbleX = bubbleParams.x + root.width / 2f
        val bubbleY = bubbleParams.y + root.height / 2f
        val targetX = screenWidth() / 2f
        val targetY = topInset() + (TARGET_OFFSET_DP + TARGET_SIZE_DP / 2) * density
        return hypot(bubbleX - targetX, bubbleY - targetY)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showProfileMenu() {
        val root = bubbleRoot ?: return
        if (stashed || menuView != null || profiles.value.size < 2) return
        root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val view = composeView {
            val list by profiles.collectAsStateWithLifecycle()
            ProfileMenu(list) { id ->
                onSelectProfile(id)
                dismissProfileMenu()
            }
        }
        lifecycleOwner.attachTo(view)
        view.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                menuClosedByOutsideTapAt = SystemClock.uptimeMillis()
                dismissProfileMenu()
            }
            false
        }
        val params = overlayParams(watchOutside = true).apply {
            gravity = Gravity.TOP or side.gravity
            x = bubbleParams.x
            y = bubbleParams.y
            alpha = 0f
        }
        // The menu's height is only known after layout; place it above the bubble, or
        // below when there is no room, then reveal it.
        view.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                if (v.height == 0) return
                v.removeOnLayoutChangeListener(this)
                val above = bubbleParams.y - v.height
                params.y = if (above > 0) above else bubbleParams.y + root.height
                params.alpha = 1f
                update(v, params)
            }
        })
        try {
            windowManager.addView(view, params)
            menuView = view
            menuTimeout = scope.launch {
                delay(MENU_TIMEOUT_MS)
                dismissProfileMenu()
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not show the profile menu", e)
        }
    }

    private fun composeView(content: @Composable () -> Unit) = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
        setContent {
            val look by appearance.collectAsStateWithLifecycle()
            BubbleTheme(look, content)
        }
    }

    private fun overlayParams(touchable: Boolean = true, watchOutside: Boolean = false) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) or
            (if (watchOutside) WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH else 0),
        PixelFormat.TRANSLUCENT
    ).apply {
        // Positions are computed against the whole display, so the window must not be
        // shifted inside the system bars.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
        // The system otherwise animates every position change. When the bubble shrinks its
        // left edge moves, so the content would snap into place while the window slid after
        // it, and drags would trail the finger.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) setCanPlayMoveAnimation(false)
    }

    private fun update(view: View, params: WindowManager.LayoutParams = bubbleParams) {
        if (!view.isAttachedToWindow) return
        try {
            windowManager.updateViewLayout(view, params)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Overlay was already removed", e)
        }
    }

    private fun removeSafely(view: View) {
        try {
            windowManager.removeView(view)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Overlay was already removed", e)
        }
    }

    private fun windowWidthPx(mode: BubbleMode): Int = windowPx(mode.windowWidth, mode)

    private fun windowHeightPx(mode: BubbleMode): Int = windowPx(mode.windowHeight, mode)

    private fun windowPx(size: Dp, mode: BubbleMode): Int = (size.value * scales.value.of(mode) * density).roundToInt()

    private fun clampY(y: Int, height: Int): Int {
        val min = topInset()
        val max = screenHeight() - bottomInset() - height
        return y.coerceIn(min, max.coerceAtLeast(min))
    }

    /** dockedX is the gravity offset that keeps the bubble clear of a side system bar. */
    private fun dockedX(): Int = edgeMargin + if (restSide == Side.END) endInset() else startInset()

    private fun startInset(): Int = systemBarInsets()?.left ?: 0

    private fun endInset(): Int = systemBarInsets()?.right ?: 0

    private fun topInset(): Int = systemBarInsets()?.top ?: (24 * density).roundToInt()

    private fun bottomInset(): Int = systemBarInsets()?.bottom ?: (48 * density).roundToInt()

    private fun systemBarInsets(): Insets? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val insets = windowManager.currentWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        Insets.toCompatInsets(insets)
    } else {
        null
    }

    private fun screenWidth(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        windowManager.currentWindowMetrics.bounds.width()
    } else {
        context.resources.displayMetrics.widthPixels
    }

    private fun screenHeight(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        windowManager.currentWindowMetrics.bounds.height()
    } else {
        context.resources.displayMetrics.heightPixels
    }

    private val Side.gravity: Int get() = if (this == Side.START) Gravity.START else Gravity.END

    private companion object {
        const val TAG = "BubbleOverlay"
        const val POSITION_PREFS = "bubble_position"
        const val KEY_START_SIDE = "start_side"
        const val KEY_Y = "y"
        const val KEY_STASHED = "stashed"

        // The window's shadow padding plus enough of the bubble to see and grab.
        const val STASH_VISIBLE_DP = 28
        const val SNAP_DURATION_MS = 280L
        const val MENU_TIMEOUT_MS = 6000L
        const val OUTSIDE_TAP_GRACE_MS = 400L
        const val SHRINK_DELAY_MS = 450L
        const val TARGET_OFFSET_DP = 24
        const val TARGET_SIZE_DP = 96
    }
}

/**
 * releasedPastEdge says whether a bubble let go at [x] (from the left edge of a screen
 * [screenWidth] wide) was pushed far enough past either side to be stashed there.
 */
internal fun releasedPastEdge(x: Int, width: Int, screenWidth: Int, startInset: Int = 0, endInset: Int = 0): Boolean {
    val overhang = (width * STASH_OVERHANG).toInt()
    return x < startInset - overhang || x + width > screenWidth - endInset + overhang
}

private const val STASH_OVERHANG = 0.3f
