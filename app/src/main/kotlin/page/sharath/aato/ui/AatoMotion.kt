package page.sharath.aato.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.IntOffset

/**
 * Material 3 Expressive-calibrated motion physics tokens:
 * tactile spatial springs for drawers/sheets/buttons + crisp effect eases.
 */
object AatoMotion {
    // Expressive spatial springs (fluid, physically responsive, zero sluggishness)
    val DrawerSpringFloat: SpringSpec<Float> = spring(dampingRatio = 0.86f, stiffness = 420f)
    val BoneSpringFloat: SpringSpec<Float> = spring(dampingRatio = 0.84f, stiffness = 360f)
    val BoneSpringOffset: SpringSpec<IntOffset> = spring(dampingRatio = 0.84f, stiffness = 360f)
    val SnappySpring: SpringSpec<Float> = spring(dampingRatio = 0.72f, stiffness = 580f)
    val DetentSpring: SpringSpec<Float> = spring(dampingRatio = 0.78f, stiffness = 460f)
    val GentleSpring: SpringSpec<Float> = spring(dampingRatio = 0.90f, stiffness = 300f)

    val BoneEase: CubicBezierEasing = CubicBezierEasing(0.20f, 0f, 0f, 1f)

    const val PAGE_PUSH_MS: Int = 240
    const val PAGE_POP_MS: Int = 210
    const val MENU_IN_MS: Int = 140
    const val MENU_OUT_MS: Int = 100
    const val TOAST_IN_MS: Int = 180
    const val FAST_MS: Int = 140
}
