package com.finance.tracker

import com.finance.tracker.app.appDestinations
import com.finance.tracker.app.titleKeyFor
import com.finance.tracker.core.AppPage
import com.finance.tracker.core.AppRoute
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
    }

    @Test
    fun adminIsNotAWorkspaceChildRoute() {
        assertEquals(AppPage.NOT_FOUND, parseAppRoute("/workspace/w1/admin").page)
        assertEquals(AppPage.NOT_FOUND, parseAppRoute("/admin/system-settings").page)
    }

    @Test
    fun adminDoesNotAppearInTheMainNavigation() {
        assertTrue(appDestinations.none { it.page == AppPage.SYSTEM_ADMIN })
        assertEquals("navigation_system_admin", titleKeyFor(AppPage.SYSTEM_ADMIN))
    }
}
