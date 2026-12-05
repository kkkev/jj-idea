package `in`.kkkev.jjidea.ui.common

import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.ex.CustomComponentAction
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import `in`.kkkev.jjidea.JujutsuBundle
import `in`.kkkev.jjidea.ui.log.JujutsuFilterComponent
import java.awt.Cursor
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent

/**
 * The filter strip's "»" button (jj-idea-z3ov, GitHub #171): the last component of the toolbar, which
 * [FilterPriorityLayoutStrategy] sizes to nothing until a filter is hidden for lack of width. Click-only
 * — it lists exactly the hidden filters, and choosing one opens that filter's own popup under this
 * button, since the hidden chip has no position on screen.
 */
internal class FilterOverflowButton : JBLabel(AllIcons.Ide.Link) {
    init {
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        border = JBUI.Borders.empty(0, 2)
        toolTipText = JujutsuBundle.message("log.filter.overflow.tooltip")
        addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = showMenu()
            }
        )
    }

    /** Filters the layout left without room: siblings it gave no width. */
    internal fun hiddenFilters(): List<JujutsuFilterComponent> =
        parent?.components.orEmpty().filterIsInstance<JujutsuFilterComponent>().filter { it.width == 0 }

    private fun showMenu() {
        val hidden = hiddenFilters()
        if (hidden.isEmpty()) return
        val group = DefaultActionGroup(hidden.map { OpenFilterAction(it) })
        JBPopupFactory.getInstance()
            .createActionGroupPopup(null, group, DataManager.getInstance().getDataContext(this), null, true)
            .showUnderneathOf(this)
    }

    private inner class OpenFilterAction(private val filter: JujutsuFilterComponent) :
        AnAction(filter.displayName + filter.valueText.let { if (it.isEmpty()) "" else ": $it" }) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun actionPerformed(e: AnActionEvent) = filter.openPopup(this@FilterOverflowButton)
    }
}

/** Toolbar wrapper for [FilterOverflowButton]; it takes no action of its own. */
internal class FilterOverflowAction : AnAction(), CustomComponentAction {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun createCustomComponent(presentation: Presentation, place: String): JComponent = FilterOverflowButton()

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = true
    }

    override fun actionPerformed(e: AnActionEvent) = Unit
}
