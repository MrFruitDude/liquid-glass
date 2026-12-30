/*
 * Copyright (c) 2026 Starbright Lab.
 * Copyright (c) 2026 MrFruitDude and the contributors of this library.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package io.github.mrfruitdude.liquidglass

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Something whose depth can be asked for: how far inside its outline a point lies, in px, and negative outside. */
public fun interface DepthField {
  /** The depth at [x], [y]. */
  public fun depth(x: Float, y: Float): Float
}

/**
 * A rectangle of glass, in px with y downwards. A capsule has corners of half its short side.
 *
 * @property smoothing how gradually the corners bend in: 0 is a quarter circle, 1 a continuous corner
 * @property presence how much there is of the glass, 0 to 1, while it comes or goes
 */
public data class GlassRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val topLeft: Float,
    val topRight: Float = topLeft,
    val bottomRight: Float = topLeft,
    val bottomLeft: Float = topLeft,
    val smoothing: Float = 1f,
    val presence: Float = 1f,
) : DepthField {
  /** Its short side. */
  public val side: Float
    get() = min(width, height)

  /** The right edge. */
  public val right: Float
    get() = left + width

  /** The lower edge. */
  public val bottom: Float
    get() = top + height

  override fun depth(x: Float, y: Float): Float = outline(x, y, FloatArray(2))

  /** The depth at [x], [y], and which way the edge next to it faces, as x and y, into [normal]. As in shapes.glsl. */
  public fun outline(x: Float, y: Float, normal: FloatArray): Float {
    val hw = width / 2f
    val hh = height / 2f
    val px = x - left - hw
    val py = y - top - hh
    val c = corner(if (px < 0f) (if (py < 0f) 0 else 3) else if (py < 0f) 1 else 2)
    val r = c.radius
    val e = c.power
    val sx = if (px < 0f) -1f else 1f
    val sy = if (py < 0f) -1f else 1f
    val qx = abs(px) - (hw - r)
    val qy = abs(py) - (hh - r)
    val m = max(qx, qy)
    if (min(qx, qy) <= 0f) {
      normal[0] = if (qx > qy) sx else 0f
      normal[1] = if (qx > qy) 0f else sy
      return r - m
    }
    val ux = max(qx / m, 1e-4f)
    val uy = max(qy / m, 1e-4f)
    val f = (ux.pow(e) + uy.pow(e)).pow(1f / e)
    val gx = (ux / f).pow(e - 1f)
    val gy = (uy / f).pow(e - 1f)
    val l = sqrt(gx * gx + gy * gy)
    normal[0] = gx / l * sx
    normal[1] = gy / l * sy
    return (r - f * m) / l
  }

  /** From where a corner bends, and the power of its superellipse. */
  internal class Corner(val radius: Float, val power: Float)

  /** [i] counts clockwise from the top left. */
  internal fun corner(i: Int): Corner {
    val half = max(side / 2f, 0.01f)
    val r = (when (i) { 0 -> topLeft; 1 -> topRight; 2 -> bottomRight; else -> bottomLeft }).coerceIn(0.01f, half)
    val k = (half / r).coerceIn(1f, 1f + 0.18f * smoothing)
    return Corner(r * k, 2f + 2.5f * (k - 1f))
  }

  /** Between this one (0) and [to] (1), or a little beyond either. */
  public fun lerp(to: GlassRect, t: Float): GlassRect {
    fun mix(a: Float, b: Float) = a + (b - a) * t
    return GlassRect(
        mix(left, to.left), mix(top, to.top), max(mix(width, to.width), 0f), max(mix(height, to.height), 0f),
        max(mix(topLeft, to.topLeft), 0f), max(mix(topRight, to.topRight), 0f),
        max(mix(bottomRight, to.bottomRight), 0f), max(mix(bottomLeft, to.bottomLeft), 0f),
        mix(smoothing, to.smoothing).coerceIn(0f, 1f), mix(presence, to.presence).coerceIn(0f, 1f))
  }

  /** How far apart the two are; 0 where they touch or overlap. */
  public fun gap(other: GlassRect): Float {
    val dx = max(max(other.left - right, left - other.right), 0f)
    val dy = max(max(other.top - bottom, top - other.bottom), 0f)
    return sqrt(dx * dx + dy * dy)
  }
}

/**
 * Several rectangles that melt together where they come close, as shapes.glsl works them out. [melt] is how much their
 * depths may differ for that, in px; see [meltOf].
 */
public class GlassField(public val rects: List<GlassRect>, public val melt: Float) : DepthField {
  override fun depth(x: Float, y: Float): Float = outline(x, y, FloatArray(2))

  /** The depth at [x], [y], and which way the edge faces, into [normal]. */
  public fun outline(x: Float, y: Float, normal: FloatArray): Float {
    val h = FloatArray(2)
    var gx = 0f
    var gy = 0f
    var d = -1e5f
    val k = max(melt, 1e-3f)
    for (r in rects) {
      val e = r.outline(x, y, h)
      val t = max(k - abs(d - e), 0f)
      val part = t / (2f * k)
      val share = if (d > e) part else 1f - part
      gx += (h[0] - gx) * share
      gy += (h[1] - gy) * share
      d = max(d, e) + t * t / (4f * k)
    }
    val l = sqrt(gx * gx + gy * gy)
    normal[0] = if (l > 1e-4f) gx / l else 0f
    normal[1] = if (l > 1e-4f) gy / l else -1f
    return d / max(l, 0.5f)
  }

  /** Helps to use it. */
  public companion object {
    /** The [melt] with which shapes [spacing] apart just begin to swell towards each other and join well before they touch. */
    public fun meltOf(spacing: Float): Float = 1.5f * spacing
  }
}
