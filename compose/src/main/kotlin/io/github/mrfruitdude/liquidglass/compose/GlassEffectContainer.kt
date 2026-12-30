/*
 * Copyright (c) 2026 Starbright Lab.
 * Copyright (c) 2026 MrFruitDude and the contributors of this library.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */
package io.github.mrfruitdude.liquidglass.compose

import android.graphics.Matrix as AndroidMatrix
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import io.github.mrfruitdude.liquidglass.GlassField
import io.github.mrfruitdude.liquidglass.GlassFinger
import io.github.mrfruitdude.liquidglass.GlassRect
import io.github.mrfruitdude.liquidglass.GlassShaders
import io.github.mrfruitdude.liquidglass.engine.GlassBody
import io.github.mrfruitdude.liquidglass.engine.GlassOutline
import io.github.mrfruitdude.liquidglass.engine.GlassPainter
import io.github.mrfruitdude.liquidglass.engine.GlassTechnique
import kotlinx.coroutines.launch

/** Where the names of [Modifier.glassEffectID] and [Modifier.glassEffectUnion] count. Make one with [rememberGlassNamespace]. */
@Stable public class GlassNamespace internal constructor()

/** A namespace for as long as this is in the composition: what `@Namespace` is in SwiftUI. */
@Composable public fun rememberGlassNamespace(): GlassNamespace = remember { GlassNamespace() }

/** What [GlassEffectContainer] does unless it is told otherwise. */
public object GlassEffectContainerDefaults {
  /** Shapes this far apart begin to melt together. */
  public val spacing: Dp = 10.dp

  /** How glass comes and goes. */
  public val animationSpec: FiniteAnimationSpec<Float> = spring(dampingRatio = 0.8f, stiffness = 320f)
}

/**
 * Draws all glass in [content] together, behind it. That is less work than each on its own; pieces of the same [Glass] melt
 * into one where they are closer than [spacing]; and they turn into one another as they come and go, see
 * [Modifier.glassEffectID], [Modifier.glassEffectUnion] and [Modifier.glassEffectTransition].
 *
 *     GlassEffectContainer(spacing = 20.dp) {
 *       Row {
 *         Icon(Modifier.glassEffect().glassEffectID("play", namespace))
 *         if (more) Icon(Modifier.glassEffect().glassEffectID("next", namespace))
 *       }
 *     }
 *
 * Unlike in SwiftUI no `withAnimation` is needed: glass that comes or goes moves by [animationSpec]. The places of what stays
 * change at once unless the layout itself is animated.
 */
@Composable
public fun GlassEffectContainer(
    modifier: Modifier = Modifier,
    spacing: Dp = GlassEffectContainerDefaults.spacing,
    animationSpec: FiniteAnimationSpec<Float> = GlassEffectContainerDefaults.animationSpec,
    content: @Composable BoxScope.() -> Unit,
) {
  Box(modifier then GlassContainerElement(spacing, animationSpec), content = content)
}

private data class GlassContainerElement(val spacing: Dp, val animationSpec: FiniteAnimationSpec<Float>) : ModifierNodeElement<GlassContainerNode>() {
  override fun create() = GlassContainerNode(spacing, animationSpec)

  override fun update(node: GlassContainerNode) {
    node.spacing = spacing
    node.animationSpec = animationSpec
    node.invalidateDraw()
  }

  override fun InspectorInfo.inspectableProperties() {
    name = "glassEffectContainer"
    properties["spacing"] = spacing
  }
}

/** Draws the glass of every [GlassEffectNode] in it. */
internal class GlassContainerNode(var spacing: Dp, var animationSpec: FiniteAnimationSpec<Float>) :
    Modifier.Node(), DrawModifierNode, GlobalPositionAwareModifierNode, CompositionLocalConsumerModifierNode, TraversableNode {
  override val traverseKey: Any
    get() = Key

  /** A piece of glass in here. */
  private class Member(val node: GlassEffectNode) {
    /** Not yet asked where it comes from. */
    var fresh = true
    /** On its way from [from], or from nothing where that is null; null once it is there. */
    var coming: Animatable<Float, *>? = null
    var from: GlassRect? = null
    var fades = false
    /** Where it was last seen, for when it is gone. */
    var rect: GlassRect? = null
    var body: GlassBody? = null
    var name: Name? = null
    var transition = GlassEffectTransition.matchedGeometry
  }

  /** Glass that is gone but still seen. */
  private class Ghost(val rect: GlassRect, val body: GlassBody, val name: Name?, val transition: GlassEffectTransition) {
    var fresh = true
    var going: Animatable<Float, *>? = null
    var to: Member? = null
    var seen = rect
  }

  private val members = ArrayList<Member>()
  private val ghosts = ArrayList<Ghost>()
  private var painter: GlassPainter? = null
  private var coordinates: LayoutCoordinates? = null
  private var drawn = false
  private val before = BeforeFrames { if (drawn) refresh() }
  private val matrix = AndroidMatrix()

  override fun onAttach() {
    drawn = false
    painter = GlassPainter(GlassDebug.technique ?: GlassTechnique.best())
    before.start(this)
  }

  override fun onDetach() {
    before.stop()
    painter?.release()
    painter = null
    members.clear()
    ghosts.clear()
    coordinates = null
  }

  fun add(n: GlassEffectNode) {
    members += Member(n)
    if (isAttached) invalidateDraw()
  }

  fun remove(n: GlassEffectNode) {
    val i = members.indexOfFirst { it.node === n }
    if (i < 0) return
    val m = members.removeAt(i)
    for (g in ghosts) if (g.to === m) g.to = null
    val r = m.rect
    val b = m.body
    if (r != null && b != null && drawn) ghosts += Ghost(r, b, m.name, m.transition)
    if (isAttached) invalidateDraw()
  }

  /** How much of the content of [n] is seen while its glass comes. */
  fun contentAlpha(n: GlassEffectNode): Float {
    val m = members.firstOrNull { it.node === n } ?: return 1f
    val t = m.coming?.value ?: return if (m.fresh && drawn) 0f else 1f
    // Not before most of the way is done.
    return ((t - 0.35f) / 0.5f).coerceIn(0f, 1f)
  }

  override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
    this.coordinates = coordinates
    if (drawn) refresh()
  }

  override fun ContentDrawScope.draw() {
    refresh()
    drawIntoCanvas { painter?.draw(it.nativeCanvas) }
    drawn = true
    drawContent()
  }

  // --- one frame ---------------------------------------------------------------------------------

  private fun refresh() {
    val here = coordinates?.takeIf { it.isAttached } ?: return
    val p = painter ?: return
    val density = requireDensity()
    val near = with(density) { spacing.toPx() }
    var finger = GlassFinger.None

    val placed = ArrayList<Member>()
    val alone = ArrayList<GlassBody>()
    for (m in members) {
      val n = m.node
      val c = n.coordinates?.takeIf { it.isAttached } ?: continue
      val size = c.size.toSize()
      if (n.glass.isIdentity || size.minDimension <= 0f) {
        m.rect = null
        continue
      }
      val box = here.localBoundingBoxOf(c, clipBounds = false)
      val s = n.shapeAt(size)
      val f = n.finger(size, box.topLeft)
      if (f.strength > finger.strength || finger === GlassFinger.None) finger = f
      m.name = n.name
      m.transition = n.transition
      m.body = GlassBody(emptyList(), n.glass.parameters, n.glass.tintArgb, GlassField.meltOf(near))
      val r = s.rect
      if (r == null) {
        // Any other outline is drawn by itself, and does not move.
        m.rect = null
        m.fresh = false
        s.outline?.let { alone += GlassBody(emptyList(), n.glass.parameters, n.glass.tintArgb, outline = moved(m, it, box)) }
        continue
      }
      m.rect = n.grown(r, size).placed(box, size)
      placed += m
    }

    if (!drawn) for (m in placed) m.fresh = false
    comeAndGo(placed, near)

    // One body for each look, and in it one shape for each piece or union.
    val looks = LinkedHashMap<GlassBody, ArrayList<GlassRect>>()
    val unions = LinkedHashMap<Pair<Name, GlassBody>, ArrayList<Pair<Member, GlassRect>>>()
    for (m in placed) {
      val body = m.body ?: continue
      val r = seen(m) ?: continue
      val u = m.node.union
      if (u != null) unions.getOrPut(u to body) { ArrayList() } += m to r else looks.getOrPut(body) { ArrayList() } += r
    }
    for ((key, all) in unions) looks.getOrPut(key.second) { ArrayList() } += united(all)
    for (g in ghosts) looks.getOrPut(g.body) { ArrayList() } += g.seen
    val bodies = looks.flatMap { (b, rects) -> rects.chunked(GlassShaders.MOST_SHAPES).map { b.copy(rects = it) } }
    val source = if (inBackdrop()) null else currentValueOf(LocalGlassBackdrop)?.sourceFor(here, matrix, density)
    p.update(bodies + alone, density.density, source, matrix, finger)
  }

  /** A shape of a view of [size] where the view is: in [box], which may be larger or smaller if a layer scales it. */
  private fun GlassRect.placed(box: Rect, size: Size): GlassRect {
    val kx = box.width / size.width
    val ky = box.height / size.height
    val k = minOf(kx, ky)
    return copy(
        left = box.left + left * kx, top = box.top + top * ky, width = width * kx, height = height * ky,
        topLeft = topLeft * k, topRight = topRight * k, bottomRight = bottomRight * k, bottomLeft = bottomLeft * k)
  }

  private fun inBackdrop(): Boolean {
    val b = currentValueOf(LocalGlassBackdrop)?.coordinates ?: return false
    var c: LayoutCoordinates? = coordinates
    while (c != null) {
      if (c === b) return true
      c = c.parentCoordinates
    }
    return false
  }

  /** All shapes of one union as one: around all of them, with the corners that a shape of that size has. */
  private fun united(all: List<Pair<Member, GlassRect>>): GlassRect {
    if (all.size == 1) return all[0].second
    val box = all.map { (_, r) -> Rect(r.left, r.top, r.right, r.bottom) }.reduce { a, b ->
      Rect(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
    }
    val n = all[0].first.node
    val r = shapeOf(n.shape, box.size, LayoutDirection.Ltr, requireDensity()).rect ?: all[0].second
    return r.copy(left = r.left + box.left, top = r.top + box.top, presence = all.maxOf { it.second.presence })
  }

  /** Decides for what is new and what is gone where it comes from and where it goes, once each. */
  private fun comeAndGo(placed: List<Member>, near: Float) {
    for (m in placed) {
      if (!m.fresh) continue
      m.fresh = false
      val rect = m.rect ?: continue
      val same = ghosts.firstOrNull { it.name != null && it.name == m.name }
      if (same != null) {
        // It has only changed its place.
        ghosts -= same
        m.from = same.seen
        start(m)
        continue
      }
      when (m.transition) {
        GlassEffectTransition.identity -> Unit
        GlassEffectTransition.materialize -> {
          m.fades = true
          start(m)
        }
        GlassEffectTransition.matchedGeometry -> {
          val other = placed.filter { it !== m && !it.fresh && it.coming == null }.mapNotNull { it.rect }.minByOrNull { it.gap(rect) }
          m.from = other?.takeIf { it.gap(rect) <= near + 1f }?.seed()
          m.fades = m.from == null
          start(m)
        }
      }
    }
    val done = ArrayList<Ghost>()
    // A copy, as an animation that takes no time ends right here.
    for (g in ghosts.toList()) {
      if (g.fresh) {
        g.fresh = false
        if (g.transition == GlassEffectTransition.identity) {
          done += g
          continue
        }
        if (g.transition == GlassEffectTransition.matchedGeometry) {
          g.to = placed.filter { (it.rect ?: return@filter false).gap(g.rect) <= near + 1f }.minByOrNull { it.rect!!.gap(g.rect) }
        }
        val a = Animatable(0f)
        g.going = a
        coroutineScope.launch {
          a.animateTo(1f, animationSpec)
          ghosts -= g
          invalidateDraw()
        }
      }
      val t = g.going?.value ?: 1f
      val to = g.to?.rect
      g.seen = if (to != null) g.rect.lerp(to.seed(), t) else g.rect.copy(presence = (1f - t).coerceIn(0f, 1f) * g.rect.presence)
    }
    ghosts -= done.toSet()
  }

  /** What glass grows from inside of this: a point in its middle. Two shapes of the same size in one place would swell. */
  private fun GlassRect.seed() = copy(left = left + width / 2f, top = top + height / 2f, width = 0f, height = 0f, topLeft = 0f, topRight = 0f, bottomRight = 0f, bottomLeft = 0f)

  private fun start(m: Member) {
    val a = Animatable(0f)
    m.coming = a
    coroutineScope.launch {
      a.animateTo(1f, animationSpec)
      m.coming = null
      m.from = null
      m.fades = false
      m.node.takeIf { it.isAttached }?.invalidateDraw()
      invalidateDraw()
    }
  }

  /** Where [m] is right now. */
  private fun seen(m: Member): GlassRect? {
    val r = m.rect ?: return null
    val t = m.coming?.value ?: return r
    m.from?.let { return it.lerp(r, t) }
    return if (m.fades) r.copy(presence = t.coerceIn(0f, 1f)) else r
  }

  private class Moved(val of: Any, val at: Offset, val outline: GlassOutline)

  private val outlines = HashMap<Member, Moved>()

  /** [o] where [m] is in the container. */
  private fun moved(m: Member, o: GlassOutline, box: Rect): GlassOutline {
    outlines.keys.retainAll(members.toSet())
    outlines[m]?.let { if (it.of === o && it.at == box.topLeft) return it.outline }
    return o.movedBy(box.left, box.top).also { outlines[m] = Moved(o, box.topLeft, it) }
  }

  companion object Key
}
