package com.finance.tracker

import com.finance.tracker.core.*
import com.finance.tracker.data.ImportCurrencyRequirementResultDto
import com.finance.tracker.data.toDomain
import com.finance.tracker.domain.*
import com.finance.tracker.presentation.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ImportAccountViewModelTest {
    @Test fun importUsesCatalogOnceAndReplacesAccountsOnRefresh() = runTest {
        accountTask { vm, repo, _ ->
            vm.restore(listOf(Account(9, "目录账户", "cash", true, listOf("CNY"))))
            advanceUntilIdle()
            assertEquals(0, repo.directoryReads)
            assertEquals(listOf(ImportAccountListItem("9", "目录账户", "cash", true, listOf("CNY"))), vm.state.value.accounts)
            vm.refreshAccounts()
            advanceUntilIdle()
            assertEquals(1, repo.directoryReads)
            assertEquals(listOf(repo.current.accountId), vm.state.value.accounts.map { it.id })
        }
    }

    @Test fun reloadedCatalogReplacesOldDetailsWithoutLosingUndo() = runTest {
        accountTask { vm, repo, _ ->
            vm.restore()
            advanceUntilIdle()
            vm.update(repo.current, accountPatch("Temporary"))
            advanceUntilIdle()
            vm.loadAccount("1")
            advanceUntilIdle()
            assertTrue("1" in vm.state.value.currentAccounts)
            vm.restore(listOf(Account(1, "日常余额", "cash", true, listOf("CNY"))))
            advanceUntilIdle()
            assertEquals("日常余额", vm.state.value.accounts.single().name)
            assertTrue(vm.state.value.currentAccounts.isEmpty())
            assertEquals(setOf("1"), vm.state.value.changedAccountIds)
        }
    }

    @Test fun onlineFrozenUndoSurvivesGoingOfflineBeforeItsFirstRequest() = runTest {
        for (pauseAtVerification in listOf(false, true)) accountTask { vm, repo, recovery ->
            vm.restore(); advanceUntilIdle()
            val original = repo.current
            vm.update(original, accountPatch("Temporary")); advanceUntilIdle()
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            var online = true
            val pause: suspend (String) -> Unit = { entered.complete(Unit); release.await() }
            if (pauseAtVerification) recovery.beforeVerify = pause else recovery.beforeAdd = pause
            vm.undo(canSubmit = { online })
            entered.await(); online = false; release.complete(Unit); advanceUntilIdle()
            assertEquals(1, repo.writes.size)
            val key = recovery.keys().single()
            assertEquals(listOf(key), vm.state.value.pendingKeys)
            assertEquals("network_unavailable", vm.state.value.undoFailures["1"])
            online = true; advanceUntilIdle()
            assertEquals(1, repo.writes.size)
            vm.retryOriginal(key); advanceUntilIdle()
            val retry = repo.writes.last()
            assertEquals(2, repo.writes.size)
            assertEquals(key, retry.key)
            assertEquals(2L, retry.revision)
            assertEquals(accountPatch(original.name), retry.patch)
            assertTrue(recovery.keys().isEmpty())
        }
    }

    @Test fun undoCannotPrepareANewWriteAfterItsAccountReadGoesOffline() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle()
        vm.update(repo.current, accountPatch("Temporary")); advanceUntilIdle()
        assertEquals(1, repo.writes.size)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var online = true
        repo.beforeAccount = { entered.complete(Unit); release.await() }
        vm.undo(canSubmit = { online })
        entered.await(); online = false; release.complete(Unit); advanceUntilIdle()
        assertEquals(1, repo.writes.size)
        assertTrue(recovery.keys().isEmpty())
        assertTrue(vm.state.value.pendingKeys.isEmpty())
        assertTrue(vm.state.value.needsExitDecision)
        assertEquals("network_unavailable", vm.state.value.undoFailures["1"])
    } }

    @Test fun goingOfflineWhileSavingTheFirstCurrencyKeyLeavesNoUnsentBatch() = runTest { accountTask { vm, repo, recovery ->
        repo.second = accountValue().copy(accountId = "2")
        vm.restore(); advanceUntilIdle()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var online = true
        val saved = mutableListOf<String>()
        recovery.beforeAdd = { key -> saved += key; entered.complete(Unit); release.await() }
        vm.ensureCurrencies(mapOf("1" to listOf("USD"), "2" to listOf("EUR")), canSubmit = { online }) { fail("Offline batch must not continue") }
        entered.await(); online = false; release.complete(Unit); advanceUntilIdle()
        assertEquals(1, saved.size)
        assertTrue(repo.currencyCalls.isEmpty())
        assertTrue(recovery.keys().isEmpty())
        assertTrue(vm.state.value.pendingKeys.isEmpty())
        assertEquals("network_unavailable", vm.state.value.errorCode)
    } }

    @Test fun offlineReviewContinuesWithExistingCurrenciesButCannotPrepareAccountWrites() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle()
        var completed = false
        vm.ensureCurrencies(mapOf("1" to listOf("CNY")), canSubmit = { false }) { completed = true }
        advanceUntilIdle()
        assertTrue(completed)
        completed = false
        vm.ensureCurrencies(mapOf("1" to listOf("USD")), canSubmit = { false }) { completed = true }
        advanceUntilIdle()
        assertFalse(completed)
        assertTrue(repo.currencyCalls.isEmpty())
        assertTrue(recovery.keys().isEmpty())
        assertEquals("network_unavailable", vm.state.value.errorCode)
    } }

    @Test fun malformedAccountIdentityStopsAtTaskBoundary() = runTest { accountTask { vm, repo, _ ->
        repo.current = repo.current.copy(accountId = "invalid")
        vm.restore(); advanceUntilIdle()
        assertIs<IllegalStateException>(vm.state.value.internalFailure)
        assertTrue(vm.state.value.accounts.isEmpty())
    } }

    @Test fun accountSelectionReadFailureReportsOnceWithoutReturningCachedAccount() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        vm.loadAccount("1"); advanceUntilIdle()
        val failure = DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
        repo.accountFailure = failure
        val notices = mutableListOf<DomainFailure>()
        var selected: ImportAccount? = null
        vm.loadAccount("1", onLoaded = { selected = it }, onReadFailure = { notices += it })
        advanceUntilIdle()
        assertNull(selected)
        assertEquals(listOf(failure), notices)
        assertNull(vm.state.value.errorCode)
        assertNotNull(vm.state.value.currentAccounts["1"])
        repo.accountFailure = null
        vm.loadAccount("1", onLoaded = { selected = it }, onReadFailure = { notices += it })
        advanceUntilIdle()
        assertEquals("1", selected?.accountId)
        assertEquals(1, notices.size)
    } }

    @Test fun invalidAccountSelectionKeepsPersistentReasonInsteadOfTransientNotice() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        repo.accountFailure = DomainFailure("account_not_found", 404, FailureCategory.RECOVERABLE)
        var notified = false
        vm.loadAccount("1", onLoaded = { fail("Must not select a missing account") }, onReadFailure = { notified = true })
        advanceUntilIdle()
        assertFalse(notified)
        assertEquals("account_not_found", vm.state.value.errorCode)
    } }

    @Test fun unknownCurrencyWriteNeverCreatesAnotherKeyOnNextStep() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle(); repo.unknownWrite = true
        var completed = false
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { completed = true }
        advanceUntilIdle()
        val original = repo.currencyCalls.single().single()
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { completed = true }
        advanceUntilIdle()
        assertFalse(completed)
        assertEquals(listOf(listOf(original), listOf(original)), repo.currencyCalls)
        assertEquals(listOf(original.idempotencyKey), recovery.keys())
        assertEquals("account_result_unknown", vm.state.value.errorCode)
        repo.unknownWrite = false
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { completed = true }
        advanceUntilIdle()
        assertTrue(completed)
        assertEquals(listOf(original), repo.currencyCalls.last())
        assertTrue(recovery.keys().isEmpty())
    } }

    @Test fun anUnavailableCurrencyReceiptDoesNotPermitResendingTheBatch() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle()
        repo.unknownWrite = true
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { fail("No write has been confirmed") }
        advanceUntilIdle()
        val original = repo.currencyCalls.single().single()
        repo.accountReceiptFailure = DomainFailure("storage.connect", 503, FailureCategory.RECOVERABLE)
        repo.unknownWrite = false
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { fail("A failed lookup does not authorize a write") }
        advanceUntilIdle()
        assertEquals(listOf(listOf(original)), repo.currencyCalls)
        assertEquals(listOf(original.idempotencyKey), recovery.keys())
        repo.accountReceiptFailure = null
        var succeeded = false
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { succeeded = true }
        advanceUntilIdle()
        assertTrue(succeeded)
        assertEquals(listOf(listOf(original), listOf(original)), repo.currencyCalls)
    } }

    @Test fun creationPersistsKeyBeforeWireThenReadsCurrentAccountWithoutSelectingIt() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle()
        repo.beforeWrite = { assertTrue(it in recovery.keys()) }
        vm.create("Created", "cash", listOf("CNY")); advanceUntilIdle()
        assertEquals(1, repo.writes.size)
        assertTrue(recovery.keys().isEmpty())
        assertEquals("Current name", vm.state.value.currentAccounts["1"]?.name)
        assertEquals(setOf("1"), vm.state.value.changedAccountIds)
        assertTrue(vm.state.value.needsExitDecision)
    } }

    @Test fun nextStepAddsCombinedCurrenciesOnceAndReturnsTheLatestRevision() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        var completed: Map<String, ImportAccount>? = null
        vm.ensureCurrencies(mapOf("1" to listOf("CNY", "USD", "EUR", "USD"))) { completed = it }
        advanceUntilIdle()
        assertEquals(1, repo.currencyCalls.size)
        val requirement = repo.currencyCalls.single().single()
        assertEquals("1", requirement.accountId)
        assertEquals(1, requirement.revision)
        assertEquals(listOf("USD", "EUR"), requirement.currencies)
        assertEquals(listOf("CNY", "USD", "EUR"), assertNotNull(completed)["1"]?.currencies)
        assertEquals(2L, completed?.get("1")?.revision)
        assertEquals(setOf("1"), vm.state.value.changedAccountIds)
        assertTrue(repo.writes.isEmpty())
    } }

    @Test fun nextStepReusesTheSelectedSnapshotAndBatchesEveryAccountOnce() = runTest { accountTask { vm, repo, _ ->
        repo.second = accountValue(name = "Second", revision = 1).copy(accountId = "2")
        vm.restore(); advanceUntilIdle()
        vm.loadAccount("1"); advanceUntilIdle()
        vm.loadAccount("2"); advanceUntilIdle()
        val reads = repo.accountReads
        var completed: Map<String, ImportAccount>? = null
        vm.ensureCurrencies(mapOf("1" to listOf("USD"), "2" to listOf("EUR"))) { completed = it }
        advanceUntilIdle()
        assertEquals(1, repo.currencyCalls.size)
        assertEquals(listOf("1", "2"), repo.currencyCalls.single().map { it.accountId })
        assertEquals(reads, repo.accountReads)
        assertEquals(listOf("CNY", "USD"), assertNotNull(completed)["1"]?.currencies)
        assertEquals(listOf("CNY", "EUR"), completed?.get("2")?.currencies)
        assertEquals(setOf("1", "2"), vm.state.value.changedAccountIds)
        assertTrue(vm.state.value.pendingKeys.isEmpty())
        assertEquals(true, vm.state.value.currentAccounts["1"]?.capabilities?.get("can_update"))
    } }

    @Test fun nextStepWithoutMissingCurrenciesDoesNotWriteOrReadAgain() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        vm.loadAccount("1"); advanceUntilIdle()
        val reads = repo.accountReads
        var completed: Map<String, ImportAccount>? = null
        vm.ensureCurrencies(mapOf("1" to listOf("CNY"))) { completed = it }
        advanceUntilIdle()
        assertTrue(repo.currencyCalls.isEmpty())
        assertEquals(reads, repo.accountReads)
        assertEquals(1L, assertNotNull(completed)["1"]?.revision)
        assertFalse(vm.state.value.needsExitDecision)
    } }

    @Test fun suggestionSnapshotAvoidsTheFallbackRead() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        val suggested = accountValue(name = "Suggested", revision = 1)
            .copy(capabilities = mapOf("can_update" to true))
        var completed: Map<String, ImportAccount>? = null
        vm.ensureCurrencies(mapOf("1" to listOf("USD")), mapOf("1" to suggested)) { completed = it }
        advanceUntilIdle()
        assertEquals(0, repo.accountReads)
        assertEquals(1, repo.currencyCalls.single().single().revision)
        assertEquals(listOf("CNY", "USD"), assertNotNull(completed)["1"]?.currencies)
    } }

    @Test fun nextStepReadsOnceWhenTheSelectedSnapshotIsMissing() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        var completed: Map<String, ImportAccount>? = null
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { completed = it }
        advanceUntilIdle()
        assertEquals(1, repo.accountReads)
        assertEquals(listOf("CNY", "USD"), assertNotNull(completed)["1"]?.currencies)
    } }

    @Test fun partialBatchConflictKeepsSuccessfulItemsAndLeavesNoRecoveryKey() = runTest { accountTask { vm, repo, recovery ->
        repo.second = accountValue(name = "Second").copy(accountId = "2")
        vm.restore(); advanceUntilIdle()
        vm.loadAccount("1"); advanceUntilIdle()
        vm.loadAccount("2"); advanceUntilIdle()
        repo.currencyResults = { requirement ->
            if (requirement.accountId == "2")
                ImportCurrencyRequirementResult("2", null, DomainFailure("account_changed", 409, FailureCategory.RECOVERABLE))
            else null
        }
        var completed = false
        vm.ensureCurrencies(mapOf("1" to listOf("USD"), "2" to listOf("EUR"))) { completed = true }
        advanceUntilIdle()
        assertFalse(completed)
        assertEquals("account_changed", vm.state.value.errorCode)
        assertEquals(listOf("CNY", "USD"), repo.current.currencies)
        assertEquals(listOf("CNY"), repo.second?.currencies)
        assertEquals(setOf("1"), vm.state.value.changedAccountIds)
        assertTrue(vm.state.value.pendingKeys.isEmpty())
        assertTrue(recovery.keys().isEmpty())
    } }

    @Test fun batchCurrencyExpansionUndoesBackToTheSelectedSnapshot() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle()
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { }
        advanceUntilIdle()
        assertEquals(listOf("CNY", "USD"), repo.current.currencies)
        assertEquals(2L, repo.current.revision)
        assertEquals(setOf("1"), vm.state.value.changedAccountIds)
        vm.undo(); advanceUntilIdle()
        assertEquals(listOf("CNY"), repo.current.currencies)
        assertEquals(3L, repo.current.revision)
        assertTrue(vm.state.value.changedAccountIds.isEmpty())
        assertTrue(vm.state.value.pendingKeys.isEmpty())
        assertTrue(recovery.keys().isEmpty())
    } }

    @Test fun unknownBatchItemKeepsItsKeyWhileLaterSuccessfulItemsAreAdopted() = runTest { accountTask { vm, repo, recovery ->
        repo.second = accountValue(name = "Second").copy(accountId = "2")
        vm.restore(); advanceUntilIdle()
        vm.loadAccount("1"); advanceUntilIdle()
        vm.loadAccount("2"); advanceUntilIdle()
        repo.currencyResults = { requirement ->
            if (requirement.accountId == "1")
                ImportCurrencyRequirementResult("1", null, DomainFailure("account_result_unknown", 503, FailureCategory.RECOVERABLE))
            else null
        }
        var completed = false
        vm.ensureCurrencies(mapOf("1" to listOf("USD"), "2" to listOf("EUR"))) { completed = true }
        advanceUntilIdle()
        assertFalse(completed)
        assertEquals("account_result_unknown", vm.state.value.errorCode)
        // 第二项成功仍被采纳并可撤销；第一项保留原恢复键等待核实。
        assertEquals(listOf("CNY", "EUR"), repo.second?.currencies)
        assertEquals(setOf("2"), vm.state.value.changedAccountIds)
        assertEquals(1, vm.state.value.pendingKeys.size)
        assertEquals(1, recovery.keys().size)
    } }

    @Test fun snapshotReadFailureBeforeSendingLeavesNoRecoveryKey() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle()
        repo.accountFailure = DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
        var completed = false
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { completed = true }
        advanceUntilIdle()
        assertFalse(completed)
        assertEquals("network_unavailable", vm.state.value.errorCode)
        assertTrue(repo.currencyCalls.isEmpty())
        assertTrue(recovery.keys().isEmpty())
        assertTrue(vm.state.value.pendingKeys.isEmpty())
    } }

    @Test fun recoveryCapacityIsCheckedBeforeAnyKeyIsPersisted() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle()
        repeat(64) { recovery.pending += "existing-key-$it" }
        var completed = false
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { completed = true }
        advanceUntilIdle()
        assertFalse(completed)
        assertEquals("account_recovery_limit", vm.state.value.errorCode)
        assertTrue(repo.currencyCalls.isEmpty())
        assertEquals(64, recovery.keys().size)
        assertTrue(vm.state.value.pendingKeys.isEmpty())
    } }

    @Test fun serverNotCommittedPreflightClearsEveryPendingKey() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle()
        repo.currencyFailure = DomainFailure("account_unavailable", 503, FailureCategory.RECOVERABLE,
            commitState = "not_committed")
        var completed = false
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { completed = true }
        advanceUntilIdle()
        assertFalse(completed)
        assertEquals("account_unavailable", vm.state.value.errorCode)
        assertTrue(recovery.keys().isEmpty())
        assertTrue(vm.state.value.pendingKeys.isEmpty())
        assertFalse(vm.state.value.needsExitDecision)
    } }

    @Test fun failedCurrencyExpansionStaysUnresolvedForTheCallingStep() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle()
        repo.currencyFailure = DomainFailure("workspace_role_insufficient", 403, FailureCategory.RECOVERABLE)
        var completed = false
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { completed = true }
        advanceUntilIdle()
        assertFalse(completed)
        assertEquals("workspace_role_insufficient", vm.state.value.errorCode)
        assertTrue(vm.state.value.changedAccountIds.isEmpty())
        assertEquals(1, repo.currencyCalls.size)
        assertTrue(vm.state.value.pendingKeys.isEmpty())
        assertTrue(recovery.keys().isEmpty())
    } }

    @Test fun failedLocalPersistenceNeverSendsAccountCommand() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle(); recovery.failAdd = true
        vm.create("Created", "cash", listOf("CNY")); advanceUntilIdle()
        assertTrue(repo.writes.isEmpty())
        assertEquals("account_recovery_unavailable", vm.state.value.errorCode)
        assertFalse(vm.state.value.needsExitDecision)
    } }

    @Test fun cancelledPreparationReleasesOnlyKeysNotYetSubmitted() = runTest {
        for (batch in listOf(false, true)) accountTask { vm, repo, recovery ->
            repo.second = accountValue("Second").copy(accountId = "2")
            vm.restore()
            advanceUntilIdle()
            val waiting = CompletableDeferred<Unit>()
            recovery.beforeVerify = {
                waiting.complete(Unit)
                awaitCancellation()
            }
            if (batch) vm.ensureCurrencies(mapOf("1" to listOf("USD"), "2" to listOf("EUR"))) { fail("Cancelled batch") }
            else vm.create("Created", "cash", listOf("CNY"))
            waiting.await()
            assertEquals(if (batch) 2 else 1, recovery.keys().size)
            vm.detach()
            advanceUntilIdle()
            assertTrue(repo.writes.isEmpty())
            assertTrue(repo.currencyCalls.isEmpty())
            assertTrue(recovery.keys().isEmpty())
        }
    }

    @Test fun cancelledCurrencyRetryKeepsTheOriginalKey() = runTest { accountTask { vm, repo, recovery ->
        vm.restore()
        advanceUntilIdle()
        repo.unknownWrite = true
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { fail("Uncertain write") }
        advanceUntilIdle()
        val original = recovery.keys().single()
        val waiting = CompletableDeferred<Unit>()
        recovery.beforeVerify = {
            waiting.complete(Unit)
            awaitCancellation()
        }
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { fail("Cancelled retry") }
        waiting.await()
        vm.detach()
        advanceUntilIdle()
        assertEquals(listOf(original), recovery.keys())
        assertEquals(1, repo.currencyCalls.size)
    } }

    @Test fun clearedKeyCannotBeRecreatedByAccountRetryOrCurrencyExpansion() = runTest {
        for (currency in listOf(false, true)) accountTask { vm, repo, recovery ->
            vm.restore()
            advanceUntilIdle()
            repo.unknownWrite = true
            fun save() {
                if (currency) vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { fail("No verified write") }
                else vm.create("Created", "cash", listOf("CNY"))
            }
            save()
            advanceUntilIdle()
            val key = recovery.keys().single()
            recovery.complete(key)
            repo.unknownWrite = false
            save()
            advanceUntilIdle()
            assertEquals(1, repo.writes.size + repo.currencyCalls.size)
            assertTrue(recovery.keys().isEmpty())
            assertTrue(vm.state.value.changedAccountIds.isEmpty())
        }
    }

    @Test fun anAccessChangeDuringCurrencyExpansionKeepsTheWholeBatchForLookup() = runTest {
        accountTask { vm, repo, recovery ->
            repo.second = accountValue("Second").copy(accountId = "2")
            vm.restore()
            advanceUntilIdle()
            repo.currencyFailure = DomainFailure("workspace_access_denied", 403, FailureCategory.RECOVERABLE)
            vm.ensureCurrencies(mapOf("1" to listOf("USD"), "2" to listOf("EUR"))) { fail("Batch interrupted") }
            advanceUntilIdle()
            assertEquals(repo.currencyCalls.single().map { it.idempotencyKey }, recovery.keys())
        }
    }

    @Test fun ambiguousMissingReceiptNeverAuthorizesAnotherWrite() = runTest { accountTask { vm, repo, recovery ->
        vm.restore()
        advanceUntilIdle()
        repo.unknownWrite = true
        vm.create("Created", "cash", listOf("CNY"))
        advanceUntilIdle()
        val key = recovery.keys().single()
        repo.unknownWrite = false
        repo.accountReceiptFailure = DomainFailure("receipt_not_found", 404, FailureCategory.RECOVERABLE, commitState = "unknown")
        vm.retryOriginal(key)
        advanceUntilIdle()
        assertEquals(1, repo.writes.size)
        assertEquals(listOf(key), recovery.keys())
        assertTrue(vm.state.value.currentAccounts.isEmpty())
    } }

    @Test fun contradictedRejectionCannotReleaseAnAccountOrCurrencyKey() = runTest {
        val failure = DomainFailure("workspace_role_insufficient", 403, FailureCategory.RECOVERABLE, commitState = "unknown")
        accountTask { vm, repo, recovery ->
            vm.restore()
            advanceUntilIdle()
            repo.writeFailure = failure
            vm.create("Created", "cash", listOf("CNY"))
            advanceUntilIdle()
            assertEquals(listOf(repo.writes.single().key), recovery.keys())
        }
        for (wholeBatch in listOf(false, true)) accountTask { vm, repo, recovery ->
            vm.restore()
            advanceUntilIdle()
            if (wholeBatch) repo.currencyFailure = failure
            else repo.currencyResults = { ImportCurrencyRequirementResult(it.accountId, null, failure) }
            vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { fail("No verified write") }
            advanceUntilIdle()
            assertEquals(listOf(repo.currencyCalls.single().single().idempotencyKey), recovery.keys())
        }
    }

    @Test fun refusalOfRetryDoesNotDisproveOriginalWrite() = runTest { accountTask { vm, repo, recovery ->
        vm.restore()
        advanceUntilIdle()
        repo.unknownWrite = true
        vm.create("Created", "cash", listOf("CNY"))
        advanceUntilIdle()
        val key = recovery.keys().single()
        repo.writeFailure = DomainFailure("workspace_role_insufficient", 403, FailureCategory.RECOVERABLE, commitState = "not_committed")
        vm.retryOriginal(key)
        advanceUntilIdle()
        assertEquals(listOf(key, key), repo.writes.map { it.key })
        assertEquals(listOf(key), recovery.keys())
    } }

    @Test fun ambiguousBatchItemsKeepOnlyTheirOwnKeys() = runTest {
        for (status in listOf("updated", "failed")) accountTask { vm, repo, recovery ->
            repo.second = accountValue("Second").copy(accountId = "2")
            vm.restore()
            advanceUntilIdle()
            val raw = """{"account_id":"1","status":"$status",
                "account":{"account_id":"1","name":"One","type":"cash","active":true,"deleted":false,
                "account_revision":2,"currencies":["CNY","USD"],"receipt_id":"one","committed":true},
                "error":{"code":"account_changed","status":409,"message":"changed","commit_state":"not_committed"}}"""
            repo.currencyResults = { requirement ->
                if (requirement.accountId == "1") Json.decodeFromString<ImportCurrencyRequirementResultDto>(raw).toDomain() else null
            }
            vm.ensureCurrencies(mapOf("1" to listOf("USD"), "2" to listOf("EUR"))) { fail("Ambiguous batch") }
            advanceUntilIdle()
            assertEquals(listOf(repo.currencyCalls.single().first().idempotencyKey), recovery.keys())
            assertEquals(setOf("2"), vm.state.value.changedAccountIds)
            assertEquals(listOf("CNY", "EUR"), vm.state.value.currentAccounts["2"]?.currencies)
        }
    }

    @Test fun contradictoryAccountReceiptOutcomesNeverCompleteRecovery() = runTest {
        val original = accountReceipt()
        for (receipt in listOf(original.copy(status = "failed"),
            original.copy(commitOutcome = ImportCommitOutcome(true, false, emptyList())))) {
            accountTask { vm, repo, recovery ->
                recovery.add("prior-key")
                repo.receipts["prior-key"] = receipt
                vm.restore()
                advanceUntilIdle()
                assertEquals(listOf("prior-key"), recovery.keys())
                assertTrue(vm.state.value.currentAccounts.isEmpty())
            }
        }
    }

    @Test fun outerReceiptCannotOverrideUncommittedAccount() = runTest { accountTask { vm, repo, recovery ->
        recovery.add("prior-key")
        repo.receipts["prior-key"] = accountReceipt().copy(account = accountValue().copy(committed = false))
        vm.restore()
        advanceUntilIdle()
        assertEquals(listOf("prior-key"), recovery.keys())
        assertTrue(vm.state.value.currentAccounts.isEmpty())
    } }

    @Test fun aDeletedCreationCannotLeaveAnUndoStepOrASelection() = runTest { accountTask { vm, repo, recovery ->
        vm.restore()
        advanceUntilIdle()
        repo.accountFailure = DomainFailure("account_not_found", 404, FailureCategory.RECOVERABLE)
        vm.create("Created", "cash", listOf("CNY"))
        advanceUntilIdle()
        assertTrue(recovery.keys().isEmpty())
        assertTrue(vm.state.value.changedAccountIds.isEmpty())
        assertNull(vm.state.value.createdAccountId)
        assertTrue(vm.state.value.accounts.isEmpty())
        vm.undo()
        advanceUntilIdle()
        assertEquals(1, repo.writes.size)
    } }

    @Test fun unknownCreationRetriesOnlyExactOriginalAndRefreshOnlyQueries() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle(); repo.unknownWrite = true
        vm.create("Original", "cash", listOf("CNY")); advanceUntilIdle()
        val original = repo.writes.single()
        assertEquals(listOf(original.key), vm.state.value.pendingKeys)
        assertTrue(vm.state.value.currentAccounts.isEmpty())
        vm.resolve(original.key); advanceUntilIdle()
        assertEquals(listOf(original.key), vm.state.value.pendingKeys)
        vm.create("Replacement", "cash", listOf("USD")); advanceUntilIdle()
        assertEquals(1, repo.writes.size)
        vm.create("Original", "cash", listOf("CNY")); advanceUntilIdle()
        assertEquals(listOf(original, original), repo.writes)
        vm.detach()
        val restored = ImportAccountViewModel(repo, recovery)
        restored.restore(); advanceUntilIdle(); restored.retryOriginal(original.key); advanceUntilIdle()
        assertEquals(2, repo.writes.size)
        assertEquals(listOf(original.key), restored.state.value.pendingKeys)
        assertTrue(recovery.keys().contains(original.key))
    } }

    @Test fun accountMissingFromInitialDirectoryRequiresShowingItBeforeAddingCurrency() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        repo.second = accountValue().copy(accountId = "2")
        vm.ensureCurrencies(mapOf("2" to listOf("USD"))) { fail("Account was not shown") }
        advanceUntilIdle()
        assertTrue(repo.currencyCalls.isEmpty())
        assertEquals("2", vm.state.value.accounts.last().id)
        assertEquals("import_account_currency_required", vm.state.value.errorCode)
    } }

    @Test fun newlyMissingCurrencyMustBeShownBeforeItCanBeAdded() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        repo.current = repo.current.copy(currencies = listOf("USD"), revision = 2)
        vm.ensureCurrencies(mapOf("1" to listOf("CNY"))) { fail("Not yet shown") }
        advanceUntilIdle()
        assertTrue(repo.currencyCalls.isEmpty())
        assertEquals(listOf("USD"), vm.state.value.accounts.single().currencies)
        vm.ensureCurrencies(mapOf("1" to listOf("CNY"))) {}
        advanceUntilIdle()
        assertEquals(listOf("CNY"), repo.currencyCalls.single().single().currencies)
    } }

    @Test fun restoredUnknownKeyDoesNotBlockAlreadySupportedAccountsOrAuthorizeNewWrites() = runTest { accountTask { vm, repo, recovery ->
        recovery.add("prior-key")
        vm.restore(); advanceUntilIdle()
        var allowed = false
        vm.ensureCurrencies(mapOf("1" to listOf("CNY"))) { allowed = true }
        advanceUntilIdle()
        assertTrue(allowed)
        assertTrue(cashImportAccountsReadyForConfirmation(true, vm.state.value))
        vm.ensureCurrencies(mapOf("1" to listOf("USD"))) { fail("Unknown key must not trigger a new write") }
        advanceUntilIdle()
        assertTrue(repo.currencyCalls.isEmpty())
        assertEquals(listOf("prior-key"), recovery.keys())
    } }

    @Test fun knownReceiptIsFollowedByCurrentReadAndDoesNotInventUndoHistory() = runTest { accountTask { vm, repo, recovery ->
        recovery.add("prior-key")
        repo.receipts["prior-key"] = accountReceipt()
        vm.restore(); advanceUntilIdle()
        assertEquals("Current name", vm.state.value.currentAccounts["1"]?.name)
        assertTrue(vm.state.value.changedAccountIds.isEmpty())
        assertFalse(vm.state.value.needsExitDecision)
        assertTrue(recovery.keys().isEmpty())
    } }

    @Test fun twoUpdatesUndoInReverseWithContinuouslyAdvancingRevisions() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        val first = accountValue(name = "Original", revision = 1)
        repo.current = first
        vm.update(first, accountPatch("Second")); advanceUntilIdle()
        val second = repo.current
        vm.update(second, accountPatch("Third")); advanceUntilIdle()
        vm.undo(); advanceUntilIdle()
        assertEquals(listOf(1L, 2L, 3L, 4L), repo.writes.map { it.revision })
        assertEquals(listOf("Second", "Third", "Second", "Original"), repo.writes.map { (it.patch!!.fields["name"] as StructuredText).value })
        assertEquals("Original", repo.current.name)
        assertFalse(vm.state.value.needsExitDecision)
    } }

    @Test fun newAccountUndoDeactivatesBeforeDeletingAndShowsPartialFailure() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); vm.create("Created", "cash", listOf("CNY")); advanceUntilIdle()
        repo.deleteFailure = DomainFailure("account_in_use", 409, FailureCategory.RECOVERABLE)
        vm.undo(); advanceUntilIdle()
        assertEquals(listOf("create", "update", "delete"), repo.writes.map { it.kind })
        assertFalse(repo.current.active)
        assertEquals("account_in_use", vm.state.value.undoFailures["1"])
        assertTrue(vm.state.value.needsExitDecision)
        repo.deleteFailure = null
        vm.undo(); advanceUntilIdle()
        assertEquals(listOf("create", "update", "delete", "delete"), repo.writes.map { it.kind })
        assertFalse(vm.state.value.needsExitDecision)
    } }

    @Test fun concurrentAccountEditPreventsCompensationWithoutOverwritingOtherChanges() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); repo.current = accountValue(name = "Original", revision = 1)
        vm.update(repo.current, accountPatch("Our change")); advanceUntilIdle()
        repo.current = repo.current.copy(name = "Other change", revision = 3)
        vm.undo(); advanceUntilIdle()
        assertEquals(1, repo.writes.size)
        assertEquals("Other change", repo.current.name)
        assertEquals("account_changed", vm.state.value.undoFailures["1"])
        assertTrue(vm.state.value.needsExitDecision)
    } }

    @Test fun successfulWriteWithLostCurrentReadNeverRepeatsWriteOrDuplicatesUndoStep() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle(); repo.currentReadFailure = true
        vm.create("Created", "cash", listOf("CNY")); advanceUntilIdle()
        val key = recovery.keys().single()
        assertEquals(setOf("1"), vm.state.value.changedAccountIds)
        assertTrue(vm.state.value.currentAccounts.isEmpty())
        repo.currentReadFailure = false
        vm.retryOriginal(key); advanceUntilIdle()
        assertEquals(1, repo.writes.size)
        vm.undo(); advanceUntilIdle()
        assertEquals(listOf("create", "update", "delete"), repo.writes.map { it.kind })
    } }

    @Test fun commandDeeplyFreezesPatchWhileRequestIsSuspended() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle()
        val values = mutableListOf<StructuredValue>(StructuredText("USD"))
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        repo.beforeWrite = { started.complete(Unit); release.await() }
        vm.update(repo.current, StructuredObject(mapOf("currencies" to StructuredArray(values))))
        started.await(); values[0] = StructuredText("EUR"); release.complete(Unit); advanceUntilIdle()
        assertEquals(listOf(StructuredText("USD")), (repo.writes.single().patch!!.fields["currencies"] as StructuredArray).values)
    } }

    @Test fun lateSuccessfulWriteAfterDetachCannotRestoreOldOwnersState() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle()
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        repo.beforeWrite = { withContext(NonCancellable) { started.complete(Unit); release.await() } }
        vm.create("Created", "cash", listOf("CNY")); started.await()
        vm.detach(); release.complete(Unit); advanceUntilIdle()
        assertFalse(vm.state.value.ready)
        assertTrue(vm.state.value.currentAccounts.isEmpty())
        assertTrue(vm.state.value.changedAccountIds.isEmpty())
        assertEquals(1, recovery.keys().size)
    } }

    @Test fun unrelatedReceiptCannotResolveAnUnknownAccountCommand() = runTest { accountTask { vm, repo, recovery ->
        recovery.add("prior-key")
        repo.receipts["prior-key"] = accountReceipt("cash_import")
        vm.restore(); advanceUntilIdle()
        assertEquals(listOf("prior-key"), vm.state.value.pendingKeys)
        assertEquals(listOf("prior-key"), recovery.keys())
        assertTrue(vm.state.value.currentAccounts.isEmpty())
        assertEquals("unknown_error", vm.state.value.errorCode)
        assertNotNull(vm.state.value.internalFailure)
    } }

    @Test fun unknownCompensationPausesOnlyOriginalChainUntilSameRequestCompletes() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); repo.current = accountValue(name = "Original", revision = 1)
        vm.update(repo.current, accountPatch("Changed")); advanceUntilIdle()
        repo.unknownWrite = true
        vm.undo(); advanceUntilIdle()
        val command = repo.writes.last()
        assertEquals(2, repo.writes.size)
        assertEquals(listOf(command.key), vm.state.value.pendingKeys)
        vm.undo(); advanceUntilIdle()
        assertEquals(2, repo.writes.size)
        assertTrue(vm.state.value.needsExitDecision)
        repo.unknownWrite = false
        vm.retryOriginal(command.key); advanceUntilIdle()
        assertEquals(command, repo.writes.last())
        assertFalse(vm.state.value.needsExitDecision)
    } }

    @Test fun accountKeyClearFailureDoesNotDuplicateSuccessfulCompensationEvidence() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle(); recovery.failComplete = true
        vm.create("Created", "cash", listOf("CNY")); advanceUntilIdle()
        val key = recovery.keys().single()
        recovery.failComplete = false
        vm.resolve(key); advanceUntilIdle()
        assertEquals(1, repo.writes.size)
        vm.undo(); advanceUntilIdle()
        assertEquals(listOf("create", "update", "delete"), repo.writes.map { it.kind })
        assertFalse(vm.state.value.needsExitDecision)
    } }

    @Test fun otherAccountsCanUndoWhileOneAccountHasAnUnknownCompensation() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); repo.current = accountValue(name = "One", revision = 1)
        repo.second = accountValue(name = "Two", revision = 1).copy(accountId = "2")
        vm.update(repo.current, accountPatch("One changed")); advanceUntilIdle()
        vm.update(repo.second!!, accountPatch("Two changed")); advanceUntilIdle()
        repo.unknownIds += "2"
        vm.undo(); advanceUntilIdle()
        assertEquals("One", repo.current.name)
        assertEquals("Two changed", repo.second?.name)
        assertEquals(setOf("2"), vm.state.value.changedAccountIds)
        assertEquals(1, vm.state.value.pendingKeys.size)
    } }

    @Test fun permissionRefusalAfterUnknownWriteCannotEraseOriginalRecoveryKey() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle(); repo.unknownWrite = true
        vm.create("Created", "cash", listOf("CNY")); advanceUntilIdle()
        val key = recovery.keys().single()
        repo.writeFailure = DomainFailure("workspace_role_insufficient", 403, FailureCategory.RECOVERABLE)
        vm.retryOriginal(key); advanceUntilIdle()
        assertEquals(listOf(key), recovery.keys())
        assertEquals(listOf(key), vm.state.value.pendingKeys)
        assertTrue(vm.state.value.currentAccounts.isEmpty())
    } }

    @Test fun successfulReceiptForNowDeletedAccountCompletesRecoveryWithoutInventingCurrentAccount() = runTest { accountTask { vm, repo, recovery ->
        recovery.add("prior-key"); repo.receipts["prior-key"] = accountReceipt()
        repo.accountFailure = DomainFailure("account_not_found", 404, FailureCategory.RECOVERABLE)
        vm.restore(); advanceUntilIdle()
        assertTrue(recovery.keys().isEmpty())
        assertTrue(vm.state.value.pendingKeys.isEmpty())
        assertTrue(vm.state.value.currentAccounts.isEmpty())
        assertTrue(vm.state.value.accounts.isEmpty())
        assertFalse(vm.state.value.needsExitDecision)
    } }

    @Test fun mismatchedCurrentAccountFailureStatusCannotCompleteRecovery() = runTest { accountTask { vm, repo, recovery ->
        recovery.add("prior-key"); repo.receipts["prior-key"] = accountReceipt()
        repo.accountFailure = DomainFailure("account_not_found", 503, FailureCategory.RECOVERABLE)
        vm.restore(); advanceUntilIdle()
        assertEquals(listOf("prior-key"), recovery.keys())
        assertEquals(listOf("prior-key"), vm.state.value.pendingKeys)
    } }

    @Test fun interleavedAccountRenamesUndoInTrueGlobalReverseOrder() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); repo.current = accountValue(name = "One", revision = 1)
        repo.second = accountValue(name = "Two", revision = 1).copy(accountId = "2")
        vm.update(repo.current, accountPatch("Temporary")); advanceUntilIdle()
        vm.update(repo.second!!, accountPatch("One")); advanceUntilIdle()
        vm.update(repo.current, accountPatch("Two")); advanceUntilIdle()
        vm.undo(); advanceUntilIdle()
        assertEquals("One", repo.current.name)
        assertEquals("Two", repo.second?.name)
        assertFalse(vm.state.value.needsExitDecision)
        assertEquals(listOf("Temporary", "One", "Two", "Temporary", "Two", "One"), repo.writes.map { (it.patch!!.fields["name"] as StructuredText).value })
    } }

    @Test fun delayedLocalClearAfterDefiniteRefusalCannotPublishIntoDetachedState() = runTest { accountTask { vm, repo, recovery ->
        vm.restore(); advanceUntilIdle()
        repo.writeFailure = DomainFailure("workspace_role_insufficient", 403, FailureCategory.RECOVERABLE)
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        recovery.beforeComplete = { withContext(NonCancellable) { started.complete(Unit); release.await() } }
        vm.create("Created", "cash", listOf("CNY")); started.await()
        vm.detach(); release.complete(Unit); advanceUntilIdle()
        assertNull(vm.state.value.errorCode)
        assertFalse(vm.state.value.ready)
    } }

    @Test fun unknownEarlierUpdateKeepsItsOriginalOrderWhenReceiptArrivesAfterLaterAccountEdit() = runTest { accountTask { vm, repo, _ ->
        vm.restore(); advanceUntilIdle(); repo.current = accountValue(name = "One", revision = 1)
        repo.second = accountValue(name = "Two", revision = 1).copy(accountId = "2")
        repo.loseNextResponse = true
        vm.update(repo.current, accountPatch("Temporary")); advanceUntilIdle()
        val key = repo.writes.single().key
        repo.receipts[key] = accountReceipt("account_update").copy(accountRevision = 2, account = repo.current)
        vm.update(repo.second!!, accountPatch("One")); advanceUntilIdle()
        vm.resolve(key); advanceUntilIdle()
        vm.undo(); advanceUntilIdle()
        assertEquals("One", repo.current.name)
        assertEquals("Two", repo.second?.name)
        assertFalse(vm.state.value.needsExitDecision)
        assertEquals(listOf("Temporary", "One", "Two", "One"), repo.writes.map { (it.patch!!.fields["name"] as StructuredText).value })
    } }

    @Test fun resolvingFullBatchExposesRemainingKeysForAnotherReadOnlyBatch() = runTest { accountTask { vm, repo, recovery ->
        repeat(65) { recovery.add("prior-$it"); repo.receipts["prior-$it"] = accountReceipt() }
        vm.restore(); advanceUntilIdle()
        assertEquals(1, recovery.keys().size)
        assertEquals(1, vm.state.value.pendingKeys.size)
        vm.resolvePending(); advanceUntilIdle()
        assertTrue(recovery.keys().isEmpty())
        assertTrue(vm.state.value.pendingKeys.isEmpty())
        assertTrue(repo.writes.isEmpty())
    } }

    @Test fun bookingRetryKeepsTheOriginalCommandAcrossAReconnectedSession() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val recovery = AccountRecovery()
            val initial = AccountRepository().apply { unknownWrite = true }
            val vm = ImportAccountViewModel(initial, recovery, trackRecoveredCreation = true) { "first-account" }
            vm.restore(); advanceUntilIdle()
            vm.create("Daily cash", "cash", listOf("CNY")); advanceUntilIdle()
            val attempted = initial.writes.single()

            val reconnected = AccountRepository()
            vm.rebindForBooking(reconnected); advanceUntilIdle()
            assertEquals("Daily cash", vm.state.value.pendingCreation?.name)
            assertTrue(reconnected.writes.isEmpty())

            vm.create("Daily cash", "cash", listOf("CNY")); advanceUntilIdle()
            assertEquals(attempted, reconnected.writes.single())
            assertEquals("1", vm.state.value.createdAccountId)
            assertTrue(recovery.keys().isEmpty())
        } finally { Dispatchers.resetMain() }
    }

    private suspend fun TestScope.accountTask(block: suspend TestScope.(ImportAccountViewModel, AccountRepository, AccountRecovery) -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repo = AccountRepository(); val recovery = AccountRecovery(); var key = 0
            val vm = ImportAccountViewModel(repo, recovery) { "account-key-${++key}" }
            block(vm, repo, recovery)
        } finally { Dispatchers.resetMain() }
    }
}

internal fun accountValue(name: String = "Created", revision: Long = 1, active: Boolean = true, deleted: Boolean = false) =
    ImportAccount("1", name, "cash", active, listOf("CNY"), revision, deleted,
        mapOf("can_update" to true, "can_delete" to !active), "account-receipt", true)
internal fun accountPatch(name: String) = StructuredObject(mapOf("name" to StructuredText(name)))
internal fun accountReceipt(operation: String = "account_create") = ImportReceipt("account-receipt", null, operation, true,
    "2026-11-16T00:00:00Z", null, emptyMap(), null, null, null, null, "1", 1, accountValue())
private data class AccountWrite(val kind: String, val key: String, val revision: Long? = null, val name: String? = null,
    val type: String? = null, val currencies: List<String>? = null, val patch: StructuredObject? = null)
private class AccountRecovery : ImportAccountRecovery {
    var beforeAdd: suspend (String) -> Unit = {}
    var beforeVerify: suspend (String) -> Unit = {}
    var beforeComplete: suspend () -> Unit = {}
    val pending = linkedSetOf<String>(); var failAdd = false; var failComplete = false
    override suspend fun keys() = pending.toList().take(64)
    override suspend fun add(key: String) { beforeAdd(key); if (failAdd) throw DomainFailure("account_recovery_unavailable", 0, FailureCategory.RECOVERABLE); pending += key }
    override suspend fun complete(key: String) { beforeComplete(); if (failComplete) throw DomainFailure("import_recovery_unavailable", 0, FailureCategory.RECOVERABLE); pending -= key }
    override suspend fun verify(key: String): Boolean {
        beforeVerify(key)
        return key in pending
    }
}
private class AccountRepository : CashImportLifecycleRepository by TaskRepository() {
    var current = accountValue(name = "Current name")
    var second: ImportAccount? = null
    val unknownIds = mutableSetOf<String>()
    var loseNextResponse = false
    var unknownWrite = false
    var currentReadFailure = false
    var accountFailure: DomainFailure? = null
    var deleteFailure: DomainFailure? = null
    var writeFailure: DomainFailure? = null
    var currencyFailure: DomainFailure? = null
    var currencyResults: ((ImportCurrencyRequirement) -> ImportCurrencyRequirementResult?)? = null
    var accountReads = 0
    val currencyCalls = mutableListOf<List<ImportCurrencyRequirement>>()
    val writes = mutableListOf<AccountWrite>()
    val receipts = mutableMapOf<String, ImportReceipt>()
    var beforeAccount: suspend () -> Unit = {}
    var beforeWrite: suspend (String) -> Unit = {}
    var directoryReads = 0
    override suspend fun refreshAccounts() = accounts()
    override suspend fun accounts(): List<ImportAccountListItem> {
        directoryReads++
        return if (accountFailure?.code == "account_not_found" && accountFailure?.status == 404) emptyList() else listOfNotNull(current, second).map { ImportAccountListItem(it.accountId, it.name, it.type, it.active, it.currencies) }
    }
    override suspend fun account(accountId: String): ImportAccount {
        beforeAccount()
        accountReads++
        accountFailure?.let { throw it }
        if (currentReadFailure) throw DomainFailure("request_failed", 0, FailureCategory.RECOVERABLE)
        val value = if (accountId == "2") second!! else current
        return value.copy(capabilities = mapOf("can_update" to true, "can_delete" to !value.active))
    }
    override suspend fun selectionAccount(accountId: String) = account(accountId)
    override suspend fun ensureAccountCurrencies(requirements: List<ImportCurrencyRequirement>): List<ImportCurrencyRequirementResult> {
        currencyCalls += requirements
        requirements.forEach { beforeWrite(it.idempotencyKey) }
        currencyFailure?.let { throw it }
        if (unknownWrite) throw DomainFailure("account_result_unknown", 503, FailureCategory.RECOVERABLE)
        return requirements.map { requirement ->
            currencyResults?.invoke(requirement)?.let { return@map it }
            val prior = if (requirement.accountId == "2") second!! else current
            if (prior.revision != requirement.revision) return@map ImportCurrencyRequirementResult(requirement.accountId, null,
                DomainFailure("account_changed", 409, FailureCategory.RECOVERABLE))
            val result = prior.copy(currencies = (prior.currencies + requirement.currencies).distinct(),
                revision = requirement.revision + 1)
            if (requirement.accountId == "2") second = result else current = result
            // 与真实收据视图一致：不携带能力位。
            ImportCurrencyRequirementResult(requirement.accountId, result.copy(capabilities = emptyMap()), null)
        }
    }
    var accountReceiptFailure: DomainFailure? = null
    override suspend fun accountReceiptByKey(key: String): ImportReceipt {
        accountReceiptFailure?.let { throw it }
        return receipts[key] ?: throw DomainFailure("receipt_not_found", 404, FailureCategory.RECOVERABLE)
    }
    override suspend fun createAccount(name: String, type: String, currencies: List<String>, idempotencyKey: String): ImportAccount {
        beforeWrite(idempotencyKey); writes += AccountWrite("create", idempotencyKey, name = name, type = type, currencies = currencies)
        writeFailure?.let { throw it }
        if (unknownWrite) throw DomainFailure("account_result_unknown", 503, FailureCategory.RECOVERABLE)
        return accountValue()
    }
    override suspend fun updateAccount(accountId: String, revision: Long, patch: StructuredObject, idempotencyKey: String): ImportAccount {
        beforeWrite(idempotencyKey); writes += AccountWrite("update", idempotencyKey, revision, patch = patch)
        writeFailure?.let { throw it }
        if (unknownWrite || accountId in unknownIds) throw DomainFailure("account_result_unknown", 503, FailureCategory.RECOVERABLE)
        val prior = if (accountId == "2") second!! else current
        val other = if (accountId == "2") current else second
        if ((patch.fields["name"] as? StructuredText)?.value == other?.name && other != null)
            throw DomainFailure("account_name_unavailable", 409, FailureCategory.RECOVERABLE)
        assertEquals(prior.revision, revision)
        val result = prior.copy(name = (patch.fields["name"] as? StructuredText)?.value ?: prior.name,
            active = (patch.fields["active"] as? StructuredBoolean)?.value ?: prior.active,
            currencies = (patch.fields["currencies"] as? StructuredArray)?.values?.map { (it as StructuredText).value } ?: prior.currencies,
            revision = revision + 1)
        if (accountId == "2") second = result else current = result
        if (loseNextResponse) { loseNextResponse = false; throw DomainFailure("account_result_unknown", 503, FailureCategory.RECOVERABLE) }
        return result
    }
    override suspend fun deleteAccount(accountId: String, revision: Long, idempotencyKey: String): ImportAccount {
        beforeWrite(idempotencyKey); writes += AccountWrite("delete", idempotencyKey, revision)
        deleteFailure?.let { throw it }
        assertFalse(current.active); assertEquals(current.revision, revision)
        current = current.copy(deleted = true, revision = revision + 1)
        return current
    }
}
