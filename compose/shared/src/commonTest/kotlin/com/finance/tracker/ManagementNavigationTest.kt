package com.finance.tracker

import com.finance.tracker.core.AppPage
import com.finance.tracker.presentation.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ManagementNavigationTest {
    @Test
    fun directoryKeepsWorkspaceSettingsTogetherBeforeAccessAndLedger() {
        assertEquals(listOf(ManagementSection.WORKSPACE, ManagementSection.DANGER,
            ManagementSection.MEMBERS, ManagementSection.INVITATIONS, ManagementSection.PERSONAL, ManagementSection.CATEGORIES), managementSections(true))
        assertEquals(listOf(ManagementSection.WORKSPACE, ManagementSection.MEMBERS,
            ManagementSection.INVITATIONS, ManagementSection.PERSONAL, ManagementSection.CATEGORIES), managementSections(false))
    }

    @Test
    fun directoryUsesTaskOrderAndHidesDangerForNonAdministrators() {
        assertEquals(ManagementSection.entries.toList(), managementSections(true))
        assertEquals(ManagementSection.CATEGORIES, managementSections(false).last())
        assertFalse(ManagementSection.DANGER in managementSections(false))
    }

    @Test
    fun sectionsHaveTheSameTwoLevelOwnershipForEveryRole() {
        assertEquals(listOf(ManagementGroup.WORKSPACE, ManagementGroup.ACCESS, ManagementGroup.CASH_LEDGER),
            managementSections(true).map { it.group }.distinct())
        assertEquals(listOf(ManagementSection.WORKSPACE, ManagementSection.DANGER),
            managementSections(true).filter { it.group == ManagementGroup.WORKSPACE })
        assertEquals(listOf(ManagementSection.WORKSPACE),
            managementSections(false).filter { it.group == ManagementGroup.WORKSPACE })
        assertEquals(listOf(ManagementSection.MEMBERS, ManagementSection.INVITATIONS),
            managementSections(false).filter { it.group == ManagementGroup.ACCESS })
        assertEquals(listOf(ManagementSection.PERSONAL, ManagementSection.CATEGORIES),
            managementSections(false).filter { it.group == ManagementGroup.CASH_LEDGER })
    }

    @Test
    fun legacyCategoryDeepLinkChoosesTheCategorySection() {
        assertEquals(ManagementSection.CATEGORIES, initialManagementSection(AppPage.CASH_CATEGORIES))
        assertEquals(ManagementSection.WORKSPACE, initialManagementSection(AppPage.WORKSPACE_MANAGEMENT))
    }
}
