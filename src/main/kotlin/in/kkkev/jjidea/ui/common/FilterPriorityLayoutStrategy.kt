package `in`.kkkev.jjidea.ui.common

import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.toolbarLayout.ToolbarLayoutStrategy
import com.intellij.util.ui.JBInsets
import `in`.kkkev.jjidea.ui.log.JujutsuFilterComponent
import java.awt.Component
import java.awt.Dimension
import java.awt.Rectangle
import kotlin.math.max

/**
 * A horizontal toolbar layout that hides items under width pressure, like
 * [ToolbarLayoutStrategy.AUTOLAYOUT_STRATEGY] — but chooses *which* items to hide by priority
 * ([JujutsuFilterComponent]s without an applied value are hidden first) rather than strictly by
 * trailing position. Whatever stays visible keeps its original left-to-right order: nothing moves
 * as filters are applied or cleared, only visibility changes.
 *
 * Items are atomic (shown at full preferred size or hidden entirely). Hidden items get an empty
 * rectangle, and the toolbar's last component — a [FilterOverflowButton] — takes the room reserved
 * at the end and lists them on click. The platform's own "»" popup is deliberately not used: it is
 * armed by an [Int.MAX_VALUE] bound, and its hover area then runs from the first hidden item to the
 * end of the toolbar, so with a hidden filter in the middle it opened over the visible chips beyond
 * it and stayed open while the pointer was on them (jj-idea-z3ov, GitHub #171).
 */
internal object FilterPriorityLayoutStrategy : ToolbarLayoutStrategy {
    override fun calculateBounds(toolbar: ActionToolbar): List<Rectangle> = layOut(toolbar, toolbar.component.width)

    override fun calcPreferredSize(toolbar: ActionToolbar): Dimension {
        val container = toolbar.component
        if (container.componentCount == 0) return Dimension()
        val size = layOut(toolbar, Int.MAX_VALUE).reduce { acc, r -> acc.union(r) }.size
        JBInsets.addTo(size, container.insets)
        return size
    }

    override fun calcMinimumSize(toolbar: ActionToolbar): Dimension {
        val container = toolbar.component
        if (container.componentCount == 0) return Dimension()
        val chevron = (0 until container.componentCount).map { container.getComponent(it) }
            .filterIsInstance<FilterOverflowButton>().firstOrNull()?.preferredSize ?: Dimension()
        val size = Dimension(chevron)
        JBInsets.addTo(size, container.insets)
        return size
    }

    private fun isActive(component: Component) = (component as? JujutsuFilterComponent)?.isActive == true

    private fun layOut(toolbar: ActionToolbar, widthToFit: Int): List<Rectangle> {
        val container = toolbar.component
        val n = container.componentCount
        val insets = container.insets
        val available = if (widthToFit == Int.MAX_VALUE) Int.MAX_VALUE else widthToFit - insets.left - insets.right

        val components = (0 until n).map { container.getComponent(it) }
        val preferred = components.map { it.preferredSize }
        val chevronIndex = components.indexOfFirst { it is FilterOverflowButton }
        val filterIndices = (0 until n).filter { it != chevronIndex }
        val totalWidth = filterIndices.sumOf { preferred[it].width }
        val chevronWidth = if (chevronIndex >= 0) preferred[chevronIndex].width else 0

        val allFit = available == Int.MAX_VALUE || totalWidth <= available
        val included: Set<Int> = if (allFit) {
            filterIndices.toSet()
        } else {
            // Not everything fits: pick which items to keep, prioritizing active filters,
            // but preserve their original relative order among the chosen set below. Once an
            // active filter has been dropped no unapplied one may take the room it left, or an
            // applied filter would be hidden while an unapplied, narrower one shows.
            val budget = available - chevronWidth
            val priorityOrder = filterIndices.sortedBy { i -> if (isActive(components[i])) 0 else 1 }
            var used = 0
            var droppedActive = false
            val chosen = mutableSetOf<Int>()
            for (i in priorityOrder) {
                val active = isActive(components[i])
                val width = preferred[i].width
                if (used + width <= budget && (active || !droppedActive)) {
                    used += width
                    chosen += i
                } else if (active) {
                    droppedActive = true
                }
            }
            chosen
        }

        val maxHeight = preferred.maxOfOrNull { it.height } ?: 0
        var x = insets.left
        return (0 until n).map { i ->
            val size = preferred[i]
            when {
                i == chevronIndex && allFit -> Rectangle(x, insets.top, 0, 0)
                i == chevronIndex || i in included -> {
                    val y = insets.top + max(0, (maxHeight - size.height) / 2)
                    Rectangle(x, y, size.width, size.height).also { x += size.width }
                }
                else -> Rectangle(0, 0, 0, 0)
            }
        }
    }
}
