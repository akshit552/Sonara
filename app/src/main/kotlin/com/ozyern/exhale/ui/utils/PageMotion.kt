/*
 * Exhale Project Original (2026)
 * ozyern (github.com/ozyern)
 * Licensed Under GPL-3.0 | see git history for contributors
 */

package com.ozyern.exhale.ui.utils

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import com.ozyern.exhale.designsystem.MotionTokens
import com.ozyern.exhale.ui.screens.Screens

/**
 * How one page gives way to another.
 *
 * Tabs swap outright: the bar is the navigation and carries its own movement, so a fade between
 * two of them only reads as a stutter. A page opened from a tile grows out of that tile as a card,
 * the way ColorOS opens a widget into its app (see ContainerTransform), and shrinks back into it.
 * Every other pushed page (Settings, Search, song/album/artist pages without a tile) slides cleanly
 * in from the right and pops back out smoothly with parallax behind it.
 */
object PageMotion {
    const val FadeMillis = 180

    private val tabRoutes: Set<String> by lazy { Screens.MainRoutes + Screens.Explore.route }

    private fun isTabSwap(from: String?, to: String?) = from in tabRoutes && to in tabRoutes

    /** A tile was tapped to open [route]: the page grows out of it as a card (ContainerTransform). */
    private fun grows(route: String?) =
        !com.ozyern.exhale.tv.TvRuntimeConfig.lowEndTvActive && isMorphRoute(route) && isArtworkMorph()

    fun enter(from: String?, to: String?): EnterTransition = when {
        isTabSwap(from, to) -> EnterTransition.None
        com.ozyern.exhale.tv.TvRuntimeConfig.lowEndTvActive -> fadeIn(tween(110))
        // The card brings the page in itself.
        grows(to) -> EnterTransition.None
        else -> slideInHorizontally(Motion.push()) { it } +
            fadeIn(tween(MotionTokens.PageEnterMillis))
    }

    fun exit(from: String?, to: String?): ExitTransition {
        // Going forward: no page is closing, so a page left under the new one never shrinks.
        ContainerReturn.closingEntry = null
        return exitFor(from, to)
    }

    private fun exitFor(from: String?, to: String?): ExitTransition = when {
        isTabSwap(from, to) -> ExitTransition.None
        com.ozyern.exhale.tv.TvRuntimeConfig.lowEndTvActive -> fadeOut(tween(90))
        // The page the card grows over dims behind it.
        grows(to) -> fadeOut(tween(ContainerMillis), targetAlpha = ContainerDim)
        else -> slideOutHorizontally(Motion.push()) { MotionTokens.parallaxOffset(it) } +
            fadeOut(tween(MotionTokens.PushMillis), targetAlpha = MotionTokens.PushDimAlpha)
    }

    /** [closing] is the back-stack id of the page being popped. */
    fun popEnter(from: String?, to: String?, closing: String? = null): EnterTransition = when {
        isTabSwap(from, to) -> EnterTransition.None
        com.ozyern.exhale.tv.TvRuntimeConfig.lowEndTvActive -> fadeIn(tween(110))
        isMorphRoute(from) && ContainerReturn.hasValidTarget(closing) ->
            fadeIn(tween(ContainerMillis), initialAlpha = ContainerDim)
        grows(from) -> fadeIn(tween(ContainerMillis), initialAlpha = ContainerDim)
        else -> slideInHorizontally(Motion.push()) { MotionTokens.parallaxOffset(it) } +
            fadeIn(tween(MotionTokens.PushMillis), initialAlpha = MotionTokens.PushDimAlpha)
    }

    /**
     * [closing] is the back-stack id of the page being popped. Chosen as the pop starts, button or
     * gesture, so this is where the page learns it is closing (see ContainerReturn.closingEntry).
     */
    fun popExit(from: String?, to: String?, closing: String? = null): ExitTransition = when {
        isTabSwap(from, to) -> ExitTransition.None
        com.ozyern.exhale.tv.TvRuntimeConfig.lowEndTvActive -> fadeOut(tween(90))
        // Held on screen while the page shrinks into its tile (containerReturnPage draws it, in the
        // overlay), wherever that tile was when it was tapped.
        isMorphRoute(from) && ContainerReturn.hasValidTarget(closing) -> {
            ContainerReturn.closingEntry = closing
            fadeOut(tween(ContainerMillis), targetAlpha = 0.999f)
        }
        else -> slideOutHorizontally(Motion.push()) { it } +
            fadeOut(tween(MotionTokens.PageExitMillis))
    }

    /** How dark the page under a growing card gets; the blur behind it does the rest (ContainerTransform). */
    private const val ContainerDim = 0.6f
}
