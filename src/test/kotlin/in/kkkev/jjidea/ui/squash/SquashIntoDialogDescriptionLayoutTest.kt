package `in`.kkkev.jjidea.ui.squash

import com.intellij.openapi.ui.DialogWrapper
import com.intellij.testFramework.junit5.RunInEdt
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.ui.OnePixelSplitter
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import `in`.kkkev.jjidea.jj.ChangeId
import `in`.kkkev.jjidea.jj.CommitId
import `in`.kkkev.jjidea.jj.LogEntry
import `in`.kkkev.jjidea.jj.mockRepo
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** The description editor must be resizable via a divider, not capped at a fixed height (GitHub #151, jj-idea-jggv). */
@Tag("platform")
@TestApplication
@RunInEdt
class SquashIntoDialogDescriptionLayoutTest {
    private val project = projectFixture()

    @Test
    fun `description editor sits in the lower half of a vertical splitter and is not height-capped`() {
        val id = "src1"
        val source = LogEntry(
            repo = mockRepo(project.get()),
            id = ChangeId(id, id),
            commitId = CommitId(id, id),
            underlyingDescription = ""
        )
        val dialog = SquashIntoDialog(source.repo, SquashMode.PickDestination(listOf(source)), emptyList())

        val component = dialog.descriptionEditor.component
        val splitter = UIUtil.getParentOfType(OnePixelSplitter::class.java, component)
        splitter shouldNotBe null
        splitter!!.isVertical shouldBe true
        UIUtil.isAncestor(splitter.secondComponent, component) shouldBe true
        component.maximumSize.height shouldBeGreaterThan JBUI.scale(1000)

        if (!dialog.isDisposed) dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
    }
}
