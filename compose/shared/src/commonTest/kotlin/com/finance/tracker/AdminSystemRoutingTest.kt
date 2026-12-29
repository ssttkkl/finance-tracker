package com.finance.tracker

import com.finance.tracker.app.appDestinations
import com.finance.tracker.app.navigationDestinations
import com.finance.tracker.app.titleKeyFor
import com.finance.tracker.core.AppPage
import com.finance.tracker.core.AppRoute
import com.finance.tracker.core.adminPanelRedirect
import com.finance.tracker.core.adminPanelRedirectRoute
import com.finance.tracker.core.appPathForRoute
import com.finance.tracker.core.parseAppRoute
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 运维面板是独立路由：不进主导航、不挂在工作区路径下。 */
class AdminSystemRoutingTest {

    @Test
    fun adminPathResolvesToTheSystemAdminPage() {
        assertEquals(AppPage.SYSTEM_ADMIN, parseAppRoute("/admin").page)
        assertNull(parseAppRoute("/admin").workspaceId)
        assertEquals("/admin", appPathForRoute(AppRoute(AppPage.SYSTEM_ADMIN)))
        assertEquals("/admin", appPathForRoute(AppRoute(AppPage.SYSTEM_ADMIN, "w1")))
    }

    @Test
    fun adminIsNotAWorkspaceChildRoute() {
        assertEquals(AppPage.NOT_FOUND, parseAppRoute("/w/w1/admin").page)
        assertEquals(AppPage.NOT_FOUND, parseAppRoute("/admin/system-settings").page)
    }

    @Test
    fun adminAppearsInTheNavigationOnlyForSystemAdminsOnTheWeb() {
        assertTrue(appDestinations.none { it.page == AppPage.SYSTEM_ADMIN })
        assertTrue(navigationDestinations(systemAdmin = false, hasBrowserLocation = true).none { it.page == AppPage.SYSTEM_ADMIN })
        assertTrue(navigationDestinations(systemAdmin = true, hasBrowserLocation = false).none { it.page == AppPage.SYSTEM_ADMIN })
        val adminNavigation = navigationDestinations(systemAdmin = true, hasBrowserLocation = true)
        assertEquals(AppPage.SYSTEM_ADMIN, adminNavigation.last().page)
        assertEquals("navigation-item-system-admin", adminNavigation.last().semanticId)
        assertEquals(appDestinations, adminNavigation.dropLast(1))
        assertEquals("navigation_system_admin", titleKeyFor(AppPage.SYSTEM_ADMIN))
    }

    @Test
    fun nonAdminOpeningThePanelIsSentBackToTheMainPage() {
        assertEquals(AppPage.CASH_LEDGER, adminPanelRedirect(AppPage.SYSTEM_ADMIN, systemAdmin = false))
    }

    @Test
    fun adminAndOtherPagesAreNotRedirected() {
        assertNull(adminPanelRedirect(AppPage.SYSTEM_ADMIN, systemAdmin = true))
        assertNull(adminPanelRedirect(AppPage.CASH_LEDGER, systemAdmin = false))
        assertNull(adminPanelRedirect(AppPage.WORKSPACE_MANAGEMENT, systemAdmin = true))
    }

    @Test
    fun theRedirectTargetIsTheWorkspaceMainPage() {
        val redirected = adminPanelRedirectRoute(
            route = AppRoute(AppPage.SYSTEM_ADMIN),
            systemAdmin = false,
            activeWorkspaceId = "w1",
        )
        assertEquals(AppRoute(AppPage.CASH_LEDGER, workspaceId = "w1"), redirected)
        assertEquals("/w/w1/", appPathForRoute(redirected!!))
    }

    @Test
    fun theRedirectTargetWithoutAWorkspaceIsTheAccountMainPage() {
        val redirected = adminPanelRedirectRoute(
            route = AppRoute(AppPage.SYSTEM_ADMIN),
            systemAdmin = false,
            activeWorkspaceId = null,
        )
        assertEquals("/", appPathForRoute(redirected!!))
    }

    @Test
    fun theRedirectDropsFieldsThatBelongToThePanelRoute() {
        val redirected = adminPanelRedirectRoute(
            route = AppRoute(
                page = AppPage.SYSTEM_ADMIN,
                invitationToken = "token",
                unmatchedPath = "/elsewhere",
                assistantConversationId = "c1",
            ),
            systemAdmin = false,
            activeWorkspaceId = "w1",
        )
        assertEquals(AppRoute(AppPage.CASH_LEDGER, workspaceId = "w1"), redirected)
    }
}
