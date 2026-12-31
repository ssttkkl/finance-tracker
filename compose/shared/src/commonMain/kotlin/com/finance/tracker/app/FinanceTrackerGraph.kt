package com.finance.tracker.app

import com.finance.tracker.domain.CashMaintenanceRecoveryStore
import com.finance.tracker.domain.ImportAccountRecovery
import com.finance.tracker.domain.ImportRecoveryStore
import com.finance.tracker.core.InMemoryImportRecoveryStorage
import com.finance.tracker.core.createPlatformImportRecoveryStorage
import com.finance.tracker.data.ImportRecoveryScope
import com.finance.tracker.data.InMemoryCashMaintenanceRecoveryStore
import com.finance.tracker.data.ScopedCashMaintenanceRecoveryStore
import com.finance.tracker.data.ScopedImportAccountRecovery
import com.finance.tracker.data.ScopedImportRecoveryStore
import com.finance.tracker.core.TokenStore
import com.finance.tracker.core.DiagnosticLogger
import com.finance.tracker.core.createDiagnosticLogger
import com.finance.tracker.core.NoOpDiagnosticLogger
import com.finance.tracker.data.onlineImportRepository
import com.finance.tracker.data.PlatformCashImportFileSource
import com.finance.tracker.domain.AssistantSession
import com.finance.tracker.domain.BoundedFileSource
import io.github.vinceglb.filekit.PlatformFile
import com.finance.tracker.domain.Session
import com.finance.tracker.data.DemoAssistantSession
import com.finance.tracker.data.DemoCashImportLifecycleRepository
import com.finance.tracker.domain.CashImportLifecycleRepository
import com.finance.tracker.data.FinanceApiClient
import com.finance.tracker.data.seedAuditScenarios
import com.finance.tracker.data.DemoFinanceRepository
import com.finance.tracker.data.DemoSessionRepository
import com.finance.tracker.data.DemoStatementFileSource
import com.finance.tracker.data.KtorCashMaintenanceRepository
import com.finance.tracker.data.DemoCashMaintenanceRepository
import com.finance.tracker.domain.CashMaintenanceRepository
import com.finance.tracker.domain.CashCreationRepository
import com.finance.tracker.data.KtorCashCreationRepository
import com.finance.tracker.data.DemoCashCreationRepository
import com.finance.tracker.data.KtorFinanceRepository
import com.finance.tracker.data.KtorSessionRepository
import com.finance.tracker.data.KtorSystemConfigRepository
import com.finance.tracker.data.DemoSystemConfigRepository
import com.finance.tracker.data.LedgerSessionRestoration
import com.finance.tracker.data.captureCredentials
import com.finance.tracker.data.clearTokenIfCurrent
import com.finance.tracker.data.SessionCacheRepository
import com.finance.tracker.data.loginWithCredentials
import com.finance.tracker.data.registerWithCredentials
import com.finance.tracker.domain.FinanceRepository
import com.finance.tracker.domain.FileSource
import com.finance.tracker.domain.SessionRepository
import com.finance.tracker.domain.SystemConfigRepository

internal class CashRecoveryStores(
    val imports: ImportRecoveryStore,
    val importAccounts: ImportAccountRecovery,
    val bookingAccounts: ImportAccountRecovery,
    val maintenance: CashMaintenanceRecoveryStore,
)

/** 演示模式没有服务端来源；进程内恢复存储只需要一个稳定的隔离键。 */
internal const val DEMO_RECOVERY_ORIGIN = "demo://local"

internal fun createCashRecoveryStores(apiOrigin: String, session: Session, demo: Boolean): CashRecoveryStores {
    val scope = ImportRecoveryScope(
        if (demo) DEMO_RECOVERY_ORIGIN else apiOrigin,
        session.user.email,
        checkNotNull(session.activeWorkspaceId),
    )
    val storage = if (demo) InMemoryImportRecoveryStorage() else createPlatformImportRecoveryStorage()
    return CashRecoveryStores(
        imports = ScopedImportRecoveryStore(scope, storage, online = !demo),
        importAccounts = ScopedImportAccountRecovery(scope, storage),
        bookingAccounts = ScopedImportAccountRecovery(scope, storage, forManualBooking = true),
        maintenance = if (demo) InMemoryCashMaintenanceRecoveryStore() else ScopedCashMaintenanceRecoveryStore(scope, storage),
    )
}

internal val importFileSource: (PlatformFile) -> BoundedFileSource = ::PlatformCashImportFileSource

data class FinanceTrackerGraph(
    val apiClient: FinanceApiClient?,
    val sessionRepository: SessionRepository,
    val financeRepository: FinanceRepository,
    val cashMaintenanceRepository: CashMaintenanceRepository,
    val cashCreationRepository: CashCreationRepository,
    val cashImportRepository: CashImportLifecycleRepository,
    val systemConfigRepository: SystemConfigRepository,
    val diagnosticLogger: DiagnosticLogger,
    val demoStatement: FileSource? = null,
) {
    internal var assistantWorkspace: (suspend (Session) -> AssistantSession)? = null
        private set

    internal fun withAssistant(open: suspend (Session) -> AssistantSession): FinanceTrackerGraph =
        apply { assistantWorkspace = open }
}

fun createFinanceTrackerGraph(apiOrigin: String, tokenStore: TokenStore): FinanceTrackerGraph {
    val apiClient = FinanceApiClient({ apiOrigin }, tokenStore)
    val diagnosticLogger = createDiagnosticLogger()
    val remoteSessionRepository = KtorSessionRepository(apiClient)
    val sessionRepository = SessionCacheRepository(
        delegate = remoteSessionRepository,
        apiOrigin = apiOrigin,
        captureCredentials = { apiClient.captureCredentials() },
        clearRejectedToken = { apiClient.clearTokenIfCurrent(it) },
        createRestoration = { owner, ticket, credentials -> LedgerSessionRestoration(apiClient, credentials, owner, ticket) },
        authenticate = { email, password, registering, owner, ticket ->
            if (registering) apiClient.registerWithCredentials(email, password, owner, ticket)
            else apiClient.loginWithCredentials(email, password, owner, ticket)
        },
        bindSession = remoteSessionRepository::boundTo,
    )
    val cashOperations = sessionRepository.businessOperations(apiClient)
    val systemConfigRepository = KtorSystemConfigRepository(apiClient)
    return FinanceTrackerGraph(
        apiClient = apiClient,
        sessionRepository = sessionRepository,
        financeRepository = KtorFinanceRepository(apiClient, cashOperations),
        cashMaintenanceRepository = KtorCashMaintenanceRepository(apiClient, cashOperations),
        cashCreationRepository = KtorCashCreationRepository(cashOperations, sessionRepository::captureCashCreationJournal),
        cashImportRepository = onlineImportRepository(cashOperations) { session ->
            onlineImportRepository(sessionRepository.accountOperations(apiClient, session))
        },
        systemConfigRepository = systemConfigRepository,
        diagnosticLogger = diagnosticLogger,
    ).withAssistant { sessionRepository.openAssistantWorkspace(apiClient, it) }
}

fun createDemoFinanceTrackerGraph(): FinanceTrackerGraph {
    val finance = DemoFinanceRepository().apply { seedAuditScenarios() }
    return FinanceTrackerGraph(
    apiClient = null,
    sessionRepository = DemoSessionRepository(),
    financeRepository = finance,
    cashMaintenanceRepository = DemoCashMaintenanceRepository(finance),
    cashCreationRepository = DemoCashCreationRepository(finance),
    cashImportRepository = DemoCashImportLifecycleRepository(finance),
    systemConfigRepository = DemoSystemConfigRepository(),
    diagnosticLogger = NoOpDiagnosticLogger,
    demoStatement = DemoStatementFileSource(auditScenarios = true),
    ).withAssistant { DemoAssistantSession(finance) }
}
