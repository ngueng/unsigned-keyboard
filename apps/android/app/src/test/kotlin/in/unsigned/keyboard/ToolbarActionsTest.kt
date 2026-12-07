package `in`.unsigned.keyboard

import org.junit.Assert.assertEquals
import org.junit.Test

class ToolbarActionsTest {
    @Test fun defaultsPinEveryAvailableActionInOrderIncludingTranslate() {
        assertEquals("emoji:1,clipboard:1,edit:1,settings:1,incognito:1,undo:0,redo:0,voice:1,sign:0,translate:1", ToolbarActions.serialize(ToolbarActions.parse(null)))
    }

    @Test fun savedOrderAndPinsSurviveARoundTrip() {
        val saved = "redo:1,incognito:1,settings:0,emoji:0,clipboard:0,edit:1,undo:0,voice:0,sign:0,translate:0"
        assertEquals(saved, ToolbarActions.serialize(ToolbarActions.parse(saved)))
        assertEquals(listOf(ToolbarAction.REDO, ToolbarAction.INCOGNITO, ToolbarAction.EDIT), ToolbarActions.pinned(saved))
    }

    @Test fun unknownDuplicateAndPlaceholderIdsAreDroppedAndMissingActionsAppended() {
        assertEquals("incognito:0,voice:1,translate:0,emoji:1,clipboard:1,edit:1,settings:1,undo:0,redo:0,sign:0",
            ToolbarActions.serialize(ToolbarActions.parse("gif:1,incognito:0,incognito:1,voice:1,translate:0,translate:1")))
    }

    @Test fun moveReordersAndIgnoresOutOfRangeTargets() {
        val entries = ToolbarActions.parse(null)
        assertEquals("clipboard:1,emoji:1,edit:1,settings:1,incognito:1,undo:0,redo:0,voice:1,sign:0,translate:1", ToolbarActions.serialize(ToolbarActions.move(entries, 1, 0)))
        assertEquals(entries, ToolbarActions.move(entries, 0, -1))
        assertEquals(entries, ToolbarActions.move(entries, 9, 10))
    }
}
