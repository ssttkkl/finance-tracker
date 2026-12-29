package com.finance.tracker

import com.finance.tracker.presentation.AdminConfigSection
import com.finance.tracker.presentation.ManagementGroup
import com.finance.tracker.presentation.ManagementSection
import com.finance.tracker.presentation.adminConfigEntries
import com.finance.tracker.presentation.currentSettingsEntry
import com.finance.tracker.presentation.directoryEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 系统配置面板与工作区管理共用同一套分组目录与滚动高亮。 */
class SettingsDirectoryTest {

    @Test
    fun thePanelDirectoryListsConnectionsBeforeAdvancedUnderTheAssistantGroup() {
        assertEquals(listOf("connection", "advanced"), adminConfigEntries.map { it.key })
        assertEquals(listOf("assistant"), adminConfigEntries.map { it.groupKey }.distinct())
        assertEquals("admin_assistant_group", adminConfigEntries.first().groupTitleKey)
        assertEquals(listOf("admin_connection_block", "admin_advanced_block"), adminConfigEntries.map { it.titleKey })
        assertEquals(AdminConfigSection.entries.toList(), adminConfigEntries.map { it.value })
    }

    @Test
    fun theHighlightFollowsTheSectionAboveTheScrollPosition() {
        val offsets = mapOf("connection" to 0, "advanced" to 640)
        assertEquals("connection", currentSettingsEntry(adminConfigEntries, offsets, scrollPosition = 0))
        assertEquals("connection", currentSettingsEntry(adminConfigEntries, offsets, scrollPosition = 639))
        assertEquals("advanced", currentSettingsEntry(adminConfigEntries, offsets, scrollPosition = 640))
    }

    @Test
    fun theHighlightStaysOnTheLastSectionPastTheEndOfThePage() {
        val offsets = mapOf("connection" to 0, "advanced" to 640)
        assertEquals("advanced", currentSettingsEntry(adminConfigEntries, offsets, scrollPosition = 5000))
        assertEquals("connection", currentSettingsEntry(adminConfigEntries, offsets, scrollPosition = 0))
    }

    @Test
    fun offsetsOfSectionsThatLeftTheDirectoryAreIgnored() {
        val offsets = mapOf("connection" to 0, "advanced" to 640, "legacy" to 4000)
        assertEquals("advanced", currentSettingsEntry(adminConfigEntries, offsets, scrollPosition = 900))
    }

    @Test
    fun anUnmeasuredPageFallsBackToTheFirstSection() {
        assertEquals("connection", currentSettingsEntry(adminConfigEntries, emptyMap(), scrollPosition = 0))
        assertNull(currentSettingsEntry(emptyList(), emptyMap(), scrollPosition = 0))
    }

    @Test
    fun theWorkspaceDirectoryKeepsItsOwnSectionsAndGroups() {
        val entries = managementEntries()
        assertEquals(
            listOf("workspace", "danger", "members", "invitations", "categories"),
            entries.map { it.key },
        )
        assertEquals(listOf("workspace", "access", "cash-ledger"), entries.map { it.groupKey }.distinct())
        assertEquals(managementEntries().map { it.value }, entries.map { it.value })
    }

    @Test
    fun theWorkspaceHighlightFollowsMeasuredOffsetsIncludingGapsAndLargeCategories() {
        val entries = managementEntries()
        val offsets = mapOf(
            "workspace" to 0, "members" to 240, "categories" to 600, "danger" to 3600,
        )
        assertEquals("workspace", currentSettingsEntry(entries, offsets, scrollPosition = 0))
        assertEquals("members", currentSettingsEntry(entries, offsets, scrollPosition = 500))
        assertEquals("categories", currentSettingsEntry(entries, offsets, scrollPosition = 3000))
        assertEquals("danger", currentSettingsEntry(entries, offsets, scrollPosition = 3600))
    }

    private fun managementEntries() = listOf(
        ManagementSection.WORKSPACE,
        ManagementSection.DANGER,
        ManagementSection.MEMBERS,
        ManagementSection.INVITATIONS,
        ManagementSection.CATEGORIES,
    ).map { it.directoryEntry() }

    @Test
    fun workspaceSectionsKeepTheirGroupAndTitleKeys() {
        val entries = listOf(ManagementSection.WORKSPACE, ManagementSection.DANGER).map { it.directoryEntry() }
        assertEquals(listOf("workspace", "danger"), entries.map { it.key })
        assertEquals(listOf(ManagementGroup.WORKSPACE.key), entries.map { it.groupKey }.distinct())
        assertEquals(listOf(ManagementGroup.WORKSPACE.titleKey), entries.map { it.groupTitleKey }.distinct())
    }
}
