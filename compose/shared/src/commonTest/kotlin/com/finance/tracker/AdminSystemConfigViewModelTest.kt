package com.finance.tracker

import com.finance.tracker.domain.AssistantConnectionTest
import com.finance.tracker.domain.AssistantModelCandidates
import com.finance.tracker.domain.DomainFailure
import com.finance.tracker.domain.FailureCategory
import com.finance.tracker.domain.SystemConfigRepository
import com.finance.tracker.domain.SystemSetting
import com.finance.tracker.domain.SystemSettings
import com.finance.tracker.presentation.AdminSystemConfigViewModel
import com.finance.tracker.presentation.AssistantSettingKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 逐字段回写：文本防抖、开关立即写、密钥只在失焦提交、冲突重新读取。 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AdminSystemConfigViewModelTest {

    private class FakeSystemConfigRepository : SystemConfigRepository {
        val updates = mutableListOf<Triple<String, String, Long>>()
        val secrets = mutableListOf<Pair<String, Long>>()
        val cleared = mutableListOf<String>()
        var loadCount = 0
        var updateFailure: DomainFailure? = null
        var testResult = AssistantConnectionTest(true, "openai", "gpt-5", "https://api.openai.com/v1/chat/completions", 42, 200, "OK")
        var models = AssistantModelCandidates(listOf("gpt-5", "gpt-4.1"), "")
        private val revisions = mutableMapOf<String, Long>()

        override suspend fun settings(): SystemSettings {
            loadCount++
            return SystemSettings(
                group = "assistant",
                settings = listOf(
                    setting(AssistantSettingKeys.PROTOCOL, "enum", "openai"),
                    setting(AssistantSettingKeys.ADDRESS, "text", "https://api.openai.com/v1"),
                    setting(AssistantSettingKeys.ADDRESS_FULL, "boolean", "false"),
                    setting(AssistantSettingKeys.MODEL, "text", "gpt-5"),
                    setting(AssistantSettingKeys.API_KEY, "secret", null, secretConfigured = secrets.any { it.first == AssistantSettingKeys.API_KEY }),
                    setting(AssistantSettingKeys.CONTEXT_WINDOW, "integer", "8192"),
                    setting(AssistantSettingKeys.MAX_OUTPUT, "integer", "4096"),
                    setting(
                        AssistantSettingKeys.ROUND_SIGNING_KEY, "secret", null,
                        secretConfigured = secrets.any { it.first == AssistantSettingKeys.ROUND_SIGNING_KEY },
                    ),
                ),
                secretWritable = true,
            )
        }

        private fun setting(key: String, type: String, value: String?, secretConfigured: Boolean = false) = SystemSetting(
            key = key,
            type = type,
            value = value,
            secretConfigured = secretConfigured,
            secretDecryptable = secretConfigured,
            revision = revisions[key] ?: 0,
            updatedBy = if (revisions.containsKey(key)) "ops@example.com" else "",
            updatedAtMs = if (revisions.containsKey(key)) 1_766_000_000_000 else 0,
        )

        override suspend fun updateValue(key: String, value: String, expectedRevision: Long): SystemSetting {
            updateFailure?.let { throw it }
            updates.add(Triple(key, value, expectedRevision))
            revisions[key] = (revisions[key] ?: 0) + 1
            return setting(key, "text", value)
        }

        override suspend fun updateSecret(key: String, secret: String, expectedRevision: Long): SystemSetting {
            secrets.add(key to expectedRevision)
            revisions[key] = (revisions[key] ?: 0) + 1
            return setting(key, "secret", null, secretConfigured = true)
        }

        override suspend fun clearSecret(key: String, expectedRevision: Long): SystemSetting {
            cleared.add(key)
            return setting(key, "secret", null, secretConfigured = false)
        }

        override suspend fun testConnection(): AssistantConnectionTest = testResult

        override suspend fun modelCandidates(): AssistantModelCandidates = models
    }

    @Test
    fun loadsSnapshotIntoEditableFields() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSystemConfigRepository()
            val viewModel = AdminSystemConfigViewModel(repository)
            viewModel.load()
            advanceUntilIdle()

            val state = viewModel.state.value
            assertFalse(state.loading)
            assertTrue(state.secretWritable)
            assertEquals("openai", state.protocol)
            assertEquals("https://api.openai.com/v1", state.value(AssistantSettingKeys.ADDRESS))
            assertEquals("gpt-5", state.value(AssistantSettingKeys.MODEL))
            assertFalse(state.field(AssistantSettingKeys.API_KEY)!!.secretConfigured)
            assertFalse(state.fullAddress)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun textEditsAreDebouncedIntoASingleWrite() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSystemConfigRepository()
            val viewModel = AdminSystemConfigViewModel(repository, debounceMillis = 700)
            viewModel.load()
            advanceUntilIdle()

            viewModel.onTextChanged(AssistantSettingKeys.ADDRESS, "https://api.openai.com")
            advanceTimeBy(300)
            viewModel.onTextChanged(AssistantSettingKeys.ADDRESS, "https://api.openai.com/v2")
            advanceUntilIdle()

            assertEquals(
                listOf(Triple(AssistantSettingKeys.ADDRESS, "https://api.openai.com/v2", 0L)),
                repository.updates,
            )
            assertEquals(1, viewModel.state.value.field(AssistantSettingKeys.ADDRESS)!!.revision)
            assertEquals("ops@example.com", viewModel.state.value.field(AssistantSettingKeys.ADDRESS)!!.updatedBy)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun leavingTheFieldWritesImmediately() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSystemConfigRepository()
            val viewModel = AdminSystemConfigViewModel(repository)
            viewModel.load()
            advanceUntilIdle()

            viewModel.onTextChanged(AssistantSettingKeys.MODEL, "gpt-4.1", immediate = true)
            advanceUntilIdle()

            assertEquals(listOf(Triple(AssistantSettingKeys.MODEL, "gpt-4.1", 0L)), repository.updates)
            assertFalse(viewModel.state.value.field(AssistantSettingKeys.MODEL)!!.saving)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun switchesWriteImmediatelyAndSecretsWaitForCommit() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSystemConfigRepository()
            val viewModel = AdminSystemConfigViewModel(repository)
            viewModel.load()
            advanceUntilIdle()

            viewModel.onChoiceChanged(AssistantSettingKeys.ADDRESS_FULL, "true")
            advanceUntilIdle()
            assertEquals(listOf(Triple(AssistantSettingKeys.ADDRESS_FULL, "true", 0L)), repository.updates)
            assertTrue(viewModel.state.value.fullAddress)

            viewModel.onSecretChanged(AssistantSettingKeys.API_KEY, "sk-live")
            advanceUntilIdle()
            assertTrue(repository.secrets.isEmpty())
            assertEquals("sk-live", viewModel.state.value.secretDraft(AssistantSettingKeys.API_KEY))

            viewModel.commitSecret()
            advanceUntilIdle()
            assertEquals(listOf(AssistantSettingKeys.API_KEY to 0L), repository.secrets)
            assertEquals("", viewModel.state.value.secretDraft(AssistantSettingKeys.API_KEY))
            assertTrue(viewModel.state.value.field(AssistantSettingKeys.API_KEY)!!.secretConfigured)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun clearingASecretIsAnExplicitAction() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSystemConfigRepository()
            val viewModel = AdminSystemConfigViewModel(repository)
            viewModel.load()
            advanceUntilIdle()
            viewModel.onSecretChanged(AssistantSettingKeys.API_KEY, "sk-live")
            viewModel.commitSecret()
            advanceUntilIdle()

            viewModel.clearSecret(AssistantSettingKeys.API_KEY)
            advanceUntilIdle()

            assertEquals(listOf(AssistantSettingKeys.API_KEY), repository.cleared)
            assertFalse(viewModel.state.value.field(AssistantSettingKeys.API_KEY)!!.secretConfigured)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun staleRevisionReloadsTheSnapshot() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSystemConfigRepository()
            val viewModel = AdminSystemConfigViewModel(repository)
            viewModel.load()
            advanceUntilIdle()
            repository.updateFailure = DomainFailure("system_setting_conflict", 409, FailureCategory.RECOVERABLE)

            viewModel.onTextChanged(AssistantSettingKeys.MODEL, "gpt-5-mini", immediate = true)
            advanceUntilIdle()

            assertEquals(AssistantSettingKeys.MODEL, viewModel.state.value.conflictKey)
            assertEquals(2, repository.loadCount)
            // 冲突后保留用户刚输入的值，只刷新版本与最后修改人。
            assertEquals("gpt-5-mini", viewModel.state.value.value(AssistantSettingKeys.MODEL))
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun invalidValuesNeverReachTheRepository() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSystemConfigRepository()
            val viewModel = AdminSystemConfigViewModel(repository)
            viewModel.load()
            advanceUntilIdle()

            viewModel.onTextChanged(AssistantSettingKeys.ADDRESS, "http://insecure.example", immediate = true)
            advanceUntilIdle()
            viewModel.onTextChanged(AssistantSettingKeys.MAX_OUTPUT, "999999", immediate = true)
            advanceUntilIdle()

            assertTrue(repository.updates.isEmpty())
            assertEquals("system_setting_value_invalid", viewModel.state.value.field(AssistantSettingKeys.ADDRESS)!!.errorCode)
            assertEquals("system_setting_value_invalid", viewModel.state.value.field(AssistantSettingKeys.MAX_OUTPUT)!!.errorCode)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun roundSigningKeyUsesTheSameSecretPathAsTheApiKey() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSystemConfigRepository()
            val viewModel = AdminSystemConfigViewModel(repository)
            viewModel.load()
            advanceUntilIdle()

            viewModel.onSecretChanged(AssistantSettingKeys.ROUND_SIGNING_KEY, "a-round-signing-key-of-32-characters")
            advanceUntilIdle()
            assertTrue(repository.secrets.isEmpty())

            viewModel.commitSecret(AssistantSettingKeys.ROUND_SIGNING_KEY)
            advanceUntilIdle()
            assertEquals(listOf(AssistantSettingKeys.ROUND_SIGNING_KEY to 0L), repository.secrets)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun connectionTestAndModelCandidatesSurfaceTheirOutcome() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = FakeSystemConfigRepository()
            val viewModel = AdminSystemConfigViewModel(repository)
            viewModel.load()
            advanceUntilIdle()

            viewModel.testConnection()
            advanceUntilIdle()
            val result = viewModel.state.value.testResult
            assertTrue(result!!.ok)
            assertEquals("OK", result.message)
            assertEquals(42, result.latencyMs)
            assertFalse(viewModel.state.value.testing)

            viewModel.loadModelOptions()
            advanceUntilIdle()
            assertEquals(listOf("gpt-5", "gpt-4.1"), viewModel.state.value.modelOptions)
            assertNull(viewModel.state.value.modelOptionsError)

            repository.models = AssistantModelCandidates(emptyList(), "assistant_models_requires_base_address")
            viewModel.loadModelOptions()
            advanceUntilIdle()
            assertEquals("assistant_models_requires_base_address", viewModel.state.value.modelOptionsError)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
