package `in`.kkkev.jjidea.ui.log

import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListPopup
import com.intellij.openapi.util.Condition
import com.intellij.ui.ClickListener
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import java.awt.*
import java.awt.event.*
import javax.swing.*
import javax.swing.border.Border

/**
 * Base class for VCS log filter components.
 *
 * Displays a filter as a clickable component with:
 * - Grey label showing filter name (e.g., "Bookmark")
 * - Value in label color when filter is active (e.g., "Bookmark: master")
 * - Dropdown arrow icon when no filter, X icon when filter is active
 */
abstract class JujutsuFilterComponent(val displayName: String) : JBPanel<JujutsuFilterComponent>(null) {
    companion object {
        // Base values that will be scaled via JBUI.scale() for HiDPI support
        private const val GAP_BEFORE_ARROW_BASE = 3
        private const val BORDER_SIZE_BASE = 2
        private const val ARC_SIZE_BASE = 10

        // Use these scaled values in the UI
        private fun gapBeforeArrow() = JBUI.scale(GAP_BEFORE_ARROW_BASE)

        private fun borderSize() = BORDER_SIZE_BASE // Border size handled by JBUI.insets()

        private fun arcSize() = ARC_SIZE_BASE // Arc size handled in paintBorder
    }

    private lateinit var nameLabel: JBLabel
    private lateinit var valueLabel: JBLabel
    private lateinit var filterButton: InlineIconButton
    private val changeListeners = mutableListOf<Runnable>()

    /**
     * Set by [setErrorText] (jj-idea-vqpn, GitHub #116's revset filter chip) when the filter's
     * currently-applied value failed to (re-)resolve — e.g. a persisted revset that stops
     * parsing after a bookmark it referenced was deleted. Non-null overrides the value label's
     * foreground with the platform's error color and becomes the chip's tooltip, so the failure
     * is visible without needing to reopen the filter's edit popup.
     */
    private var errorText: String? = null

    /** Optional icon shown before the filter name, for chips that need to stand apart from the rest. */
    protected open val leadingIcon: Icon? = null

    /** True for a chip whose value is code (a revset): shown in the editor font so it reads as an expression. */
    protected open val codeStyledValue: Boolean = false

    /** Tooltip shown while no error is set (see [setErrorText]); null for chips that don't need one. */
    protected open val hintToolTipText: String? = null

    /**
     * Initialize the UI components after the subclass is fully constructed.
     * Must be called by subclass or factory method.
     */
    fun initUi(): JComponent {
        // Create labels
        nameLabel = DynamicLabel { "$displayName: " }
        valueLabel = DynamicLabel { getCurrentText() }
        if (codeStyledValue) {
            valueLabel.font = EditorColorsManager.getInstance().globalScheme
                .getFont(EditorFontType.PLAIN)
                .deriveFont(nameLabel.font.size2D)
        }

        // Create button
        filterButton = InlineIconButton(AllIcons.Actions.Close)

        // Setup component
        setDefaultForeground()
        isFocusable = true
        border = wrapBorder(createUnfocusedBorder())
        layout = BoxLayout(this, BoxLayout.X_AXIS)

        // Set vertical alignment for all components to center
        nameLabel.alignmentY = CENTER_ALIGNMENT
        valueLabel.alignmentY = CENTER_ALIGNMENT
        filterButton.alignmentY = CENTER_ALIGNMENT

        // Add components
        leadingIcon?.let { icon ->
            add(JBLabel(icon).apply { alignmentY = CENTER_ALIGNMENT })
            add(Box.createHorizontalStrut(JBUI.scale(4)))
        }
        add(nameLabel)
        add(valueLabel)
        add(Box.createHorizontalStrut(gapBeforeArrow()))
        add(filterButton)

        // Setup filter button action
        filterButton.setActionListener {
            if (!isEnabled) return@setActionListener
            if (isValueSelected()) {
                resetFilter()
            } else {
                showPopup()
            }
        }

        updateFilterButton()

        // Setup change listener
        installChangeListener {
            setDefaultForeground()
            updateFilterButton()
            valueLabel.revalidate()
            valueLabel.repaint()
        }

        showPopupMenuOnClick()
        showPopupMenuFromKeyboard()
        indicateHovering()
        indicateFocusing()
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        applyToolTip()

        return this
    }

    /** The error if one is set, else the chip's hint; on the panel and both labels, which swallow hover. */
    private fun applyToolTip() {
        val text = errorText ?: hintToolTipText
        toolTipText = text
        if (::nameLabel.isInitialized) nameLabel.toolTipText = text
        if (::valueLabel.isInitialized) valueLabel.toolTipText = text
    }

    /**
     * Refreshes the button icon and value label to match the current filter state without
     * notifying model change listeners. Use this after silently mutating selection state
     * (e.g. restoring persisted state at init time) when triggering [notifyFilterChanged]
     * would have undesirable side-effects on the data model.
     */
    protected fun refreshPresentation() {
        setDefaultForeground()
        updateFilterButton()
        valueLabel.revalidate()
        valueLabel.repaint()
    }

    /**
     * Marks (or clears, with `null`) this filter's currently-applied value as failing to
     * (re-)resolve. See [errorText]'s doc. Safe to call before [initUi] (e.g. during restore from
     * persisted config) since it only touches state — the label/tooltip pick it up once built.
     */
    protected fun setErrorText(text: String?) {
        errorText = text
        applyToolTip()
        if (::valueLabel.isInitialized) {
            setDefaultForeground()
            valueLabel.revalidate()
            valueLabel.repaint()
        }
    }

    /**
     * Get the current display text for the filter value.
     * Returns empty string when no filter is active.
     */
    protected abstract fun getCurrentText(): String

    /**
     * Check if a value is currently selected/filtered.
     */
    protected abstract fun isValueSelected(): Boolean

    /**
     * Whether this filter currently has an applied value. Used to prioritize which filters stay
     * visible under width pressure — see `FilterPriorityLayoutStrategy`.
     */
    val isActive: Boolean get() = isValueSelected()

    /**
     * Create the action group for the popup menu.
     */
    protected abstract fun createActionGroup(): ActionGroup

    /**
     * Reset the filter to its default state.
     */
    protected abstract fun doResetFilter()

    /**
     * Condition used to preselect (highlight) a row when the popup opens, so a filter with an
     * active value reopens scrolled to and highlighting that value. Returns `null` (the default)
     * to open with no preselection.
     */
    protected open fun preselectCondition(): Condition<in AnAction>? = null

    /**
     * Opens this filter's selection popup. Used when this component is invoked as a toolbar
     * action, including from the "»" overflow menu once it no longer fits the toolbar width, where
     * [anchor] is the chevron (this chip has no on-screen position while hidden).
     */
    fun openPopup(anchor: JComponent = this) {
        if (isEnabled) showPopup(anchor)
    }

    /** The chip's current value for a list of filters (e.g. the overflow menu); blank when none is applied. */
    val valueText: String get() = if (isActive) getCurrentText() else ""

    /**
     * Add a change listener that will be notified when the filter changes.
     */
    fun addChangeListener(listener: Runnable) {
        changeListeners.add(listener)
    }

    /**
     * Notify all change listeners.
     */
    protected fun notifyFilterChanged() {
        changeListeners.forEach { it.run() }
    }

    private fun installChangeListener(onChange: Runnable) {
        addChangeListener(onChange)
    }

    private fun updateFilterButton() {
        val selected = isValueSelected() && isEnabled
        filterButton.isEnabled = isEnabled
        filterButton.setIcon(if (selected) AllIcons.Actions.Close else AllIcons.General.ArrowDown)
        filterButton.setHoveredIcon(if (selected) AllIcons.Actions.CloseHovered else AllIcons.General.ArrowDown)
        filterButton.isFocusable = selected
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        setDefaultForeground()
        updateFilterButton()
    }

    private fun setDefaultForeground() {
        setForeground(false)
    }

    private fun setOnHoverForeground() {
        setForeground(true)
    }

    private fun setForeground(isHovered: Boolean) {
        val isEnabled = isEnabled
        if (isEnabled && errorText != null) {
            valueLabel.foreground = NamedColorUtil.getErrorForeground()
            nameLabel.foreground =
                if (isHovered) {
                    if (!JBColor.isBright()) UIUtil.getLabelForeground() else UIUtil.getTextAreaForeground()
                } else {
                    UIUtil.getLabelInfoForeground()
                }
            return
        }
        if (isEnabled && isHovered) {
            nameLabel.foreground =
                if (!JBColor.isBright()) UIUtil.getLabelForeground() else UIUtil.getTextAreaForeground()
            valueLabel.foreground =
                if (!JBColor.isBright()) UIUtil.getLabelForeground() else UIUtil.getTextFieldForeground()
        } else {
            nameLabel.foreground =
                if (isEnabled) UIUtil.getLabelInfoForeground() else UIUtil.getLabelDisabledForeground()
            valueLabel.foreground = when {
                !isEnabled -> UIUtil.getLabelDisabledForeground()
                // An unset chip that still shows placeholder text (the Scope chip's `all()`) is greyed out.
                !isValueSelected() -> UIUtil.getLabelInfoForeground()
                else -> UIUtil.getLabelForeground()
            }
        }
    }

    fun resetFilter() {
        doResetFilter()
    }

    /**
     * Opens this filter's selection UI, anchored under the chip. The default builds
     * [createActionGroup] into a standard action-list popup; [JujutsuRevsetFilterComponent]
     * overrides this to show its own text-entry popup instead (jj-idea-vqpn, GitHub #116) — a
     * revset doesn't fit a fixed action list, and needs Enter-to-apply plus inline error text.
     */
    protected open fun showPopup(anchor: JComponent = this) {
        val popup = createPopupMenu()
        popup.showUnderneathOf(anchor)
    }

    private fun createPopupMenu(): ListPopup = JBPopupFactory.getInstance().createActionGroupPopup(
        null,
        createActionGroup(),
        DataManager.getInstance().getDataContext(this),
        JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
        false,
        null,
        -1,
        preselectCondition(),
        null
    )

    private fun createFocusedBorder(): Border =
        FilledRoundedBorder(UIUtil.getFocusedBorderColor(), arcSize(), borderSize(), false)

    private fun createUnfocusedBorder(): Border = JBUI.Borders.empty(borderSize())

    private fun wrapBorder(outerBorder: Border): Border =
        BorderFactory.createCompoundBorder(outerBorder, JBUI.Borders.empty(2))

    private fun indicateFocusing() {
        addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) {
                    if (!isEnabled) return
                    border = wrapBorder(createFocusedBorder())
                }

                override fun focusLost(e: FocusEvent) {
                    border = wrapBorder(createUnfocusedBorder())
                }
            }
        )
    }

    private fun showPopupMenuFromKeyboard() {
        addKeyListener(
            object : KeyAdapter() {
                override fun keyPressed(e: KeyEvent) {
                    if (!isEnabled) return
                    if (e.keyCode == KeyEvent.VK_ENTER || e.keyCode == KeyEvent.VK_DOWN) {
                        showPopup()
                    }
                    if (e.keyCode == KeyEvent.VK_DELETE) {
                        resetFilter()
                    }
                }
            }
        )
    }

    private fun showPopupMenuOnClick() {
        val clickListener = object : ClickListener() {
            override fun onClick(
                event: MouseEvent,
                clickCount: Int
            ): Boolean {
                if (!isEnabled) return false
                if (UIUtil.isCloseClick(event, MouseEvent.MOUSE_RELEASED)) {
                    resetFilter()
                } else {
                    showPopup()
                }
                return true
            }
        }
        clickListener.installOn(this)
        clickListener.installOn(valueLabel)
        clickListener.installOn(nameLabel)
    }

    private fun indicateHovering() {
        val mouseAdapter = object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                setOnHoverForeground()
            }

            override fun mouseExited(e: MouseEvent) {
                setDefaultForeground()
            }
        }
        addMouseListener(mouseAdapter)
        filterButton.addMouseListener(mouseAdapter)
        nameLabel.addMouseListener(mouseAdapter)
        valueLabel.addMouseListener(mouseAdapter)
    }

    /**
     * Dynamic label that computes text on demand.
     *
     * Note: getText() can be called during superclass initialization before textSupplier is assigned.
     */
    private class DynamicLabel(private val textSupplier: () -> String) : JBLabel("") {
        override fun getText(): String {
            // Check for null - can be called during superclass initialization
            @Suppress("SENSELESS_COMPARISON", "UNNECESSARY_SAFE_CALL")
            return textSupplier?.invoke() ?: ""
        }

        override fun getMinimumSize(): Dimension {
            val size = super.getMinimumSize()
            size.width = minOf(size.width, JBUI.scale(70))
            return size
        }
    }

    /**
     * Filled rounded border for focus indication.
     */
    private class FilledRoundedBorder(
        private val color: Color,
        private val arcSize: Int,
        private val thickness: Int,
        private val thinBorder: Boolean
    ) : Border {
        override fun paintBorder(c: Component, g: Graphics, x: Int, y: Int, width: Int, height: Int) {
            val g2d = g.create() as Graphics2D
            g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2d.color = color

            val arc = JBUI.scale(arcSize)

            // Draw outer rounded rectangle
            g2d.drawRoundRect(x, y, width - 1, height - 1, arc, arc)

            g2d.dispose()
        }

        override fun getBorderInsets(c: Component): Insets = JBUI.insets(thickness)

        override fun isBorderOpaque(): Boolean = false
    }

    /**
     * Inline icon button for dropdown/close icon.
     */
    private class InlineIconButton(private var icon: Icon) : JComponent() {
        private var hoveredIcon: Icon? = null
        private var isHovered = false
        private var actionListener: ActionListener? = null

        init {
            val size = Dimension(icon.iconWidth, icon.iconHeight)
            preferredSize = size
            minimumSize = size
            maximumSize = size

            addMouseListener(
                object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) {
                        isHovered = true
                        repaint()
                    }

                    override fun mouseExited(e: MouseEvent) {
                        isHovered = false
                        repaint()
                    }

                    override fun mouseClicked(e: MouseEvent) {
                        if (isEnabled) {
                            actionListener?.actionPerformed(
                                ActionEvent(this@InlineIconButton, ActionEvent.ACTION_PERFORMED, "click")
                            )
                        }
                    }
                }
            )
        }

        fun setIcon(icon: Icon) {
            this.icon = icon
            val size = Dimension(icon.iconWidth, icon.iconHeight)
            preferredSize = size
            minimumSize = size
            maximumSize = size
            repaint()
        }

        fun setHoveredIcon(icon: Icon) {
            this.hoveredIcon = icon
            repaint()
        }

        fun setActionListener(listener: (ActionEvent) -> Unit) {
            this.actionListener = ActionListener(listener)
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val iconToPaint = if (isHovered && hoveredIcon != null) hoveredIcon!! else icon
            // Center the icon vertically within the component bounds
            val x = 0
            val y = (height - iconToPaint.iconHeight) / 2
            iconToPaint.paintIcon(this, g, x, y)
        }
    }
}
