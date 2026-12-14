package `in`.kkkev.jjidea.vcs.history

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.DefaultActionGroup
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

class JujutsuHistoryProviderAdditionalActionsTest {
    @Test
    fun `additionalFileHistoryActions returns empty when group is absent or empty`() {
        val actionManager = mockk<ActionManager>()
        every { actionManager.getAction(FILE_HISTORY_ADDITIONAL_ACTIONS_GROUP_ID) } returns null
        additionalFileHistoryActions(actionManager).toList() shouldBe emptyList()

        val emptyGroup = DefaultActionGroup()
        every { actionManager.getAction(FILE_HISTORY_ADDITIONAL_ACTIONS_GROUP_ID) } returns emptyGroup
        additionalFileHistoryActions(actionManager).toList() shouldBe emptyList()
    }

    @Test
    fun `additionalFileHistoryActions flattens non-popup groups and preserves popup groups`() {
        val actionManager = mockk<ActionManager>()
        val directAction = mockk<AnAction>()
        val nestedAction = mockk<AnAction>()
        val nestedGroup = mockk<DefaultActionGroup> {
            every { isPopup } returns false
            every { getChildren(actionManager) } returns arrayOf(nestedAction)
        }
        val popupGroup = mockk<DefaultActionGroup> {
            every { isPopup } returns true
        }
        val rootGroup = mockk<DefaultActionGroup> {
            every { getChildren(actionManager) } returns arrayOf(directAction, nestedGroup, popupGroup)
        }
        every { actionManager.getAction(FILE_HISTORY_ADDITIONAL_ACTIONS_GROUP_ID) } returns rootGroup

        additionalFileHistoryActions(actionManager).toList() shouldBe listOf(
            directAction,
            nestedAction,
            popupGroup
        )
    }
}
