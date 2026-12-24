package page.sharath.aato.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.IntOffset

/**
 * Bone canonical motion physics tokens — calm, critically-damped springs and crisp eases.
 */
object AatoMotion {
    val BoneSpringFloat: SpringSpec<Float> = spring(dampingRatio = 0.9f, stiffness = 230f)
    val BoneSpringOffset: SpringSpec<IntOffset> = spring(dampingRatio = 0.9f, stiffness = 230f)
    val SnappySpring: SpringSpec<Float> = spring(dampingRatio = 0.78f, stiffness = 520f)
    val DetentSpring: SpringSpec<Float> = spring(dampingRatio = 0.84f, stiffness = 420f)
    val GentleSpring: SpringSpec<Float> = spring(dampingRatio = 0.92f, stiffness = 280f)

    val BoneEase: CubicBezierEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

    const val PAGE_PUSH_MS: Int = 230
    const val PAGE_POP_MS: Int = 210
    const val MENU_IN_MS: Int = 130
    const val MENU_OUT_MS: Int = 95
    const val TOAST_IN_MS: Int = 180
    const val FAST_MS: Int = 140
}
