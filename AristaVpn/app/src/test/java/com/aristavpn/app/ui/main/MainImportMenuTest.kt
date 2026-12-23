package com.aristavpn.app.ui.main

import com.aristavpn.app.ui.mobile.main.component.MainMoreMenuAction
import com.aristavpn.app.ui.mobile.main.component.ServerMenuAction
import com.aristavpn.app.ui.mobile.main.component.serverMenuActions
import com.aristavpn.app.ui.tv.main.tvMoreMenuActions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MainImportMenuTest {

    @Test
    fun tvMoreMenuOmitsActionsHiddenFromTheMobileAndTvMenus() {
        assertEquals(
            listOf(
                MainMoreMenuAction.RestartService,
                MainMoreMenuAction.DeleteAll,
                MainMoreMenuAction.DeleteInvalid,
                MainMoreMenuAction.ExportAll,
                MainMoreMenuAction.LocateSelected,
                MainMoreMenuAction.TestAll,
                MainMoreMenuAction.UpdateSubscriptionsMore,
            ),
            MainMoreMenuAction.entries - tvMoreMenuActions.toSet(),
        )
    }

    @Test
    fun regularShareMenuContainsOnlyShareActions() {
        val expected = listOf(
            ServerMenuAction.ShareQRCode,
            ServerMenuAction.ShareClipboard,
            ServerMenuAction.ShareFullContent,
        )
        assertEquals(expected, serverMenuActions(isComplexProfile = false, includeManagementActions = false))
    }

    @Test
    fun regularMoreMenuContainsEveryActionInDisplayOrder() {
        assertEquals(
            ServerMenuAction.entries,
            serverMenuActions(isComplexProfile = false, includeManagementActions = true),
        )
    }

    @Test
    fun complexShareMenuContainsOnlyFullContent() {
        assertEquals(
            listOf(ServerMenuAction.ShareFullContent),
            serverMenuActions(isComplexProfile = true, includeManagementActions = false),
        )
    }

    @Test
    fun complexMoreMenuRetainsManagementActions() {
        val expected = listOf(
            ServerMenuAction.ShareFullContent,
            ServerMenuAction.Edit,
            ServerMenuAction.Delete,
        )
        assertEquals(expected, serverMenuActions(isComplexProfile = true, includeManagementActions = true))
    }
}
