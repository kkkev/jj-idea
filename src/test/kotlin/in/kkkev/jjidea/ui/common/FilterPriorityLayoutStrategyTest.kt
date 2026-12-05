package `in`.kkkev.jjidea.ui.common

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.testFramework.junit5.RunInEdt
import com.intellij.testFramework.junit5.TestApplication
import `in`.kkkev.jjidea.actions.BackgroundActionGroup
import `in`.kkkev.jjidea.ui.log.JujutsuFilterComponent
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.JPanel

/** jj-idea-z3ov: hidden filters get no bounds the platform could turn into a hover popup, and the chevron lists them. */
@Tag("platform")
@TestApplication
@RunInEdt
class FilterPriorityLayoutStrategyTest {
    private class Chip(name: String, private val active: Boolean, width: Int = 100) : JujutsuFilterComponent(name) {
        init {
            preferredSize = Dimension(width, 20)
        }

        override fun getCurrentText() = "value"

        override fun isValueSelected() = active

        override fun createActionGroup(): ActionGroup = BackgroundActionGroup()

        override fun doResetFilter() = Unit
    }

    private fun layout(width: Int, vararg chips: Chip): List<Rectangle> {
        val button = FilterOverflowButton().apply { preferredSize = Dimension(16, 20) }
        val panel = JPanel().apply {
            chips.forEach { add(it) }
            add(button)
            setSize(width, 20)
        }
        val toolbar = mockk<ActionToolbar> { every { component } returns panel }
        return FilterPriorityLayoutStrategy.calculateBounds(toolbar)
    }

    @Test
    fun `everything fits - nothing hidden and the chevron takes no room`() {
        val bounds = layout(400, Chip("A", false), Chip("B", false), Chip("C", false))

        bounds.map { it.width } shouldBe listOf(100, 100, 100, 0)
        bounds.none { it.x == Int.MAX_VALUE || it.y == Int.MAX_VALUE } shouldBe true
    }

    @Test
    fun `an unapplied filter in the middle is hidden with an empty rectangle, never Int MAX_VALUE`() {
        val bounds = layout(250, Chip("A", true), Chip("B", false), Chip("C", true))

        // Budget 250 - 16 = 234: the two active chips stay, in their original order, then the chevron.
        bounds[0] shouldBe Rectangle(0, 0, 100, 20)
        bounds[1] shouldBe Rectangle(0, 0, 0, 0)
        bounds[2] shouldBe Rectangle(100, 0, 100, 20)
        bounds[3] shouldBe Rectangle(200, 0, 16, 20)
    }

    @Test
    fun `the chevron lists exactly the filters the layout hid`() {
        val a = Chip("A", true)
        val b = Chip("B", false)
        val c = Chip("C", true)
        val button = FilterOverflowButton().apply { preferredSize = Dimension(16, 20) }
        val panel = JPanel().apply {
            add(a)
            add(b)
            add(c)
            add(button)
            setSize(250, 20)
            layout = null
        }
        val toolbar = mockk<ActionToolbar> { every { component } returns panel }
        FilterPriorityLayoutStrategy.calculateBounds(toolbar).forEachIndexed { i, r ->
            panel.getComponent(i).bounds = r
        }

        button.hiddenFilters() shouldBe listOf(b)
    }

    @Test
    fun `an unapplied chip never shows in the room left by a dropped applied one`() {
        // Budget 210 - 16 = 194: the wide applied chip C no longer fits after A, and the narrow unapplied B must not take its place.
        val bounds = layout(210, Chip("A", true, 100), Chip("B", false, 60), Chip("C", true, 150))

        bounds[0] shouldBe Rectangle(0, 0, 100, 20)
        bounds[1] shouldBe Rectangle(0, 0, 0, 0)
        bounds[2] shouldBe Rectangle(0, 0, 0, 0)
    }

    @Test
    fun `a narrower applied chip still shows after a wider applied one is dropped`() {
        val bounds = layout(210, Chip("A", true, 150), Chip("B", true, 100), Chip("C", true, 40))

        bounds.map { it.width } shouldBe listOf(150, 0, 40, 16)
    }
}
