package ua.odesa.scrossdash.auto

import android.content.Intent
import android.graphics.Rect
import android.view.Surface
import android.view.animation.PathInterpolator
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import ua.odesa.scrossdash.SCrossApplication
import ua.odesa.scrossdash.data.db.AutoCockpitExtras
import ua.odesa.scrossdash.data.db.computeAutoCockpitExtras
import ua.odesa.scrossdash.domain.SolarTwilightHelper
import ua.odesa.scrossdash.model.DashboardState
import ua.odesa.scrossdash.service.ObdTelemetryService

class SCrossDashboardScreen(carContext: CarContext) : Screen(carContext) {

    companion object {
        const val ACTIVE_FRAME_INTERVAL_MS = 16L

        internal fun shouldRunFlowAnimation(state: DashboardState): Boolean {
            if (!state.isConnected) return false
            if (state.statusMessage.contains("STANDBY", ignoreCase = true)) return false
            if (state.speedKmh <= 0 && state.rpm <= 0) return false
            return true
        }
    }

    private val app = carContext.applicationContext as SCrossApplication
    private val renderer = BentoCanvasRenderer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var surface: Surface? = null
    private var visibleArea: Rect? = null
    private var stableArea: Rect? = null
    private var surfaceWidth: Int = 0
    private var surfaceHeight: Int = 0
    private var redrawJob: Job? = null
    private var animJob: Job? = null
    private var flowAnimJob: Job? = null
    private var resetConfirmTimeoutJob: Job? = null
    private var headlightsAutoDismissJob: Job? = null
    private var lastHeadlightsAlertActive: Boolean = false
    private var latestState: DashboardState = app.telemetryEngine.state.value
    private var latestExtras: AutoCockpitExtras = computeAutoCockpitExtras(
        expenses = app.expenseRepository.expenses.value,
        consumables = app.expenseRepository.consumables.value,
        currentOdometerKm = app.settingsRepository.settings.value.odometerKm,
        washReminderDays = app.settingsRepository.settings.value.washReminderDays
    )
    private var lastThemeMode: String = app.settingsRepository.settings.value.themeMode

    private val animInterpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f) // FastOutSlowIn

    private val surfaceCallback = object : SurfaceCallback {
        override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
            surface = surfaceContainer.surface
            surfaceWidth = surfaceContainer.width
            surfaceHeight = surfaceContainer.height
            if (surfaceContainer.width > 0 && surfaceContainer.height > 0) {
                visibleArea = Rect(0, 0, surfaceContainer.width, surfaceContainer.height)
            }
            app.setAndroidAutoDashboardForeground(true)
            renderer.snapInterpolatedValues(latestState)
            scheduleRedrawBurst()
            updateFlowAnimationLoopState()
        }

        override fun onVisibleAreaChanged(visibleArea: Rect) {
            this@SCrossDashboardScreen.visibleArea = visibleArea
            scheduleRedrawBurst()
        }

        override fun onStableAreaChanged(stableArea: Rect) {
            this@SCrossDashboardScreen.stableArea = stableArea
            scheduleRedrawBurst()
        }

        override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
            surface = null
            app.setAndroidAutoDashboardForeground(false)
            redrawJob?.cancel()
            animJob?.cancel()
            flowAnimJob?.cancel()
            flowAnimJob = null
            resetConfirmTimeoutJob?.cancel()
            resetConfirmTimeoutJob = null
            headlightsAutoDismissJob?.cancel()
            headlightsAutoDismissJob = null
        }

        override fun onClick(x: Float, y: Float) {
            renderer.handleTap(
                x = x,
                y = y,
                onResetTripConfirmed = {
                    resetConfirmTimeoutJob?.cancel()
                    resetConfirmTimeoutJob = null
                    app.telemetryEngine.resetTrip()
                    renderer.snapInterpolatedValues(app.telemetryEngine.state.value)
                },
                startAnimation = { open ->
                    resetConfirmTimeoutJob?.cancel()
                    resetConfirmTimeoutJob = null
                    triggerOverlayAnimation(open)
                },
                onRequestRedraw = {
                    drawFrame()
                    resetConfirmTimeoutJob?.cancel()
                    resetConfirmTimeoutJob = scope.launch {
                        delay(BentoCanvasRenderer.RESET_CONFIRM_WINDOW_MS + 50L)
                        drawFrame()
                    }
                },
                onDismissHeadlightsAlert = {
                    headlightsAutoDismissJob?.cancel()
                    headlightsAutoDismissJob = null
                    app.telemetryEngine.dismissHeadlightsAlert()
                    app.tripNotificationHelper.cancelHeadlightsAlert()
                    drawFrame()
                }
            )
        }
    }

    init {
        app.obdManager.start()
        if (!ObdTelemetryService.isRunning) {
            try {
                ContextCompat.startForegroundService(
                    carContext.applicationContext,
                    Intent(carContext.applicationContext, ObdTelemetryService::class.java)
                )
            } catch (_: Exception) {}
        }
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaceCallback)

        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                if (surface?.isValid == true) {
                    app.setAndroidAutoDashboardForeground(true)
                }
            }

            override fun onPause(owner: LifecycleOwner) {
                app.setAndroidAutoDashboardForeground(false)
            }

            override fun onDestroy(owner: LifecycleOwner) {
                app.setAndroidAutoDashboardForeground(false)
                redrawJob?.cancel()
                animJob?.cancel()
                flowAnimJob?.cancel()
                resetConfirmTimeoutJob?.cancel()
                headlightsAutoDismissJob?.cancel()
                scope.cancel()
            }
        })

        scope.launch {
            app.telemetryEngine.state.collect { newState ->
                val prevState = latestState
                latestState = newState
                val reconnected = !prevState.isConnected && newState.isConnected
                val tripReset = prevState.tripDistanceKm > 0.1f && newState.tripDistanceKm < 0.05f
                if (reconnected || tripReset || !shouldRunFlowAnimation(newState)) {
                    renderer.snapInterpolatedValues(newState)
                }
                handleHeadlightsAlertStateTransition(newState.headlightsAlertActive)
                updateFlowAnimationLoopState()
                drawFrame()
            }
        }

        scope.launch {
            combine(
                app.expenseRepository.expenses,
                app.expenseRepository.consumables,
                app.settingsRepository.settings
            ) { expenses, consumables, settings ->
                computeAutoCockpitExtras(
                    expenses = expenses,
                    consumables = consumables,
                    currentOdometerKm = settings.odometerKm,
                    washReminderDays = settings.washReminderDays
                )
            }.collect { extras ->
                latestExtras = extras
                drawFrame()
            }
        }

        scope.launch {
            app.settingsRepository.settings.collect { newSettings ->
                if (newSettings.themeMode != lastThemeMode) {
                    lastThemeMode = newSettings.themeMode
                    invalidate()
                }
                drawFrame()
            }
        }
    }

    fun onCarConfigUpdated() {
        drawFrame()
    }

    private fun updateFlowAnimationLoopState() {
        val currentSurface = surface
        val canAnimate = currentSurface != null && currentSurface.isValid && shouldRunFlowAnimation(latestState)
        if (canAnimate) {
            if (flowAnimJob?.isActive != true) {
                startFlowAnimationLoop()
            }
        } else {
            flowAnimJob?.cancel()
            flowAnimJob = null
        }
    }

    private fun handleHeadlightsAlertStateTransition(active: Boolean) {
        if (active && !lastHeadlightsAlertActive) {
            app.tripNotificationHelper.cancelHeadlightsAlert()
            headlightsAutoDismissJob?.cancel()
            headlightsAutoDismissJob = scope.launch {
                delay(BentoCanvasRenderer.HEADLIGHTS_AUTO_DISMISS_MS)
                app.telemetryEngine.dismissHeadlightsAlert()
                drawFrame()
            }
        } else if (!active && lastHeadlightsAlertActive) {
            headlightsAutoDismissJob?.cancel()
            headlightsAutoDismissJob = null
        }
        lastHeadlightsAlertActive = active
    }

    private fun startFlowAnimationLoop() {
        flowAnimJob?.cancel()
        flowAnimJob = scope.launch {
            var lastFrameNs = System.nanoTime()
            while (isActive) {
                delay(ACTIVE_FRAME_INTERVAL_MS) // ~60 fps silky-smooth interpolation & 48V energy flow
                val currentSurface = surface
                if (currentSurface == null || !currentSurface.isValid || !shouldRunFlowAnimation(latestState)) {
                    break
                }

                val nowNs = System.nanoTime()
                val dtSec = ((nowNs - lastFrameNs) / 1_000_000_000f).coerceIn(0.001f, 0.10f)
                lastFrameNs = nowNs

                renderer.stepAnimations(dtSec, latestState)

                val shouldRedrawGridOrOverlay =
                    renderer.activeOverlay == BentoCanvasRenderer.ActiveOverlay.NONE ||
                        renderer.activeOverlay == BentoCanvasRenderer.ActiveOverlay.TRIP_DETAILS ||
                        renderer.activeOverlay == BentoCanvasRenderer.ActiveOverlay.ECO_DETAILS ||
                        renderer.animProgress < 0.99f

                if (animJob?.isActive != true && shouldRedrawGridOrOverlay) {
                    drawFrame()
                }
            }
        }
    }

    private fun triggerOverlayAnimation(open: Boolean) {
        animJob?.cancel()
        animJob = scope.launch {
            val durationMs = 200L
            val startTime = System.currentTimeMillis()
            val startVal = renderer.animProgress
            val targetVal = if (open) 1.0f else 0.0f

            while (isActive) {
                val elapsed = System.currentTimeMillis() - startTime
                val fraction = (elapsed.toFloat() / durationMs).coerceIn(0f, 1f)
                val eased = animInterpolator.getInterpolation(fraction)
                renderer.animProgress = startVal + (targetVal - startVal) * eased
                drawFrame()
                if (fraction >= 1.0f) break
                delay(16L) // ~60 fps smooth frame loop
            }
            renderer.animProgress = targetVal
            if (!open) {
                renderer.onCloseAnimationFinished()
            }
            drawFrame()
        }
    }

    private fun scheduleRedrawBurst() {
        drawFrame()
        redrawJob?.cancel()
        redrawJob = scope.launch {
            val delays = listOf(50L, 100L, 150L, 250L, 400L, 650L, 1000L)
            for (d in delays) {
                delay(d)
                drawFrame()
            }
        }
    }

    override fun onGetTemplate(): Template {
        val currentMode = app.settingsRepository.settings.value.themeMode
        val themeLabel = when (currentMode) {
            "DARK" -> "Ніч"
            "LIGHT" -> "День"
            else -> "Авто"
        }
        val themeAction = Action.Builder()
            .setTitle(themeLabel)
            .setOnClickListener {
                val nextMode = when (app.settingsRepository.settings.value.themeMode) {
                    "AUTO" -> "DARK"
                    "DARK" -> "LIGHT"
                    else -> "AUTO"
                }
                app.settingsRepository.updateThemeMode(nextMode)
                invalidate()
                drawFrame()
            }
            .build()

        val actionStrip = ActionStrip.Builder()
            .addAction(themeAction)
            .build()

        return NavigationTemplate.Builder()
            .setActionStrip(actionStrip)
            .build()
    }

    private fun drawFrame() {
        val targetSurface = surface ?: return
        if (!targetSurface.isValid) return

        // Always constrain horizontal/bottom drawing strictly to visibleArea in Split-Screen and Fullscreen.
        val effectiveArea = when {
            visibleArea != null && !visibleArea!!.isEmpty && visibleArea!!.width() > 0 && visibleArea!!.height() > 0 -> visibleArea!!
            stableArea != null && !stableArea!!.isEmpty && stableArea!!.width() > 0 && stableArea!!.height() > 0 -> stableArea!!
            surfaceWidth > 0 && surfaceHeight > 0 -> Rect(0, 0, surfaceWidth, surfaceHeight)
            else -> null
        } ?: return

        try {
            val themeMode = app.settingsRepository.settings.value.themeMode
            val isDarkMode = SolarTwilightHelper.resolveAutoDarkMode(themeMode, carContext.isDarkMode)

            val canvas = try {
                targetSurface.lockHardwareCanvas()
            } catch (_: UnsupportedOperationException) {
                targetSurface.lockCanvas(null)
            } catch (_: IllegalStateException) {
                targetSurface.lockCanvas(null)
            }
            try {
                renderer.draw(canvas, effectiveArea, latestState, isDarkMode, latestExtras)
            } finally {
                targetSurface.unlockCanvasAndPost(canvas)
            }
        } catch (_: Exception) {
        }
    }
}
