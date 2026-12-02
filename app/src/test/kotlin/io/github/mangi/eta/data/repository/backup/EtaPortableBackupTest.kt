package io.github.mangi.eta.data.repository.backup

import android.content.Context
import io.github.mangi.eta.agent.roleplay.CharacterCardCodec
import io.github.mangi.eta.agent.skill.BUILTIN_SKILL_SOURCE
import io.github.mangi.eta.agent.skill.SkillInstallResult
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.skill.USER_SKILL_SOURCE
import io.github.mangi.eta.agent.subagent.SubagentProfileCatalog
import io.github.mangi.eta.agent.terminal.TerminalRuntime
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.db.ConversationEntity
import io.github.mangi.eta.data.db.ConversationMessageEntity
import io.github.mangi.eta.data.db.ConversationContextCheckpointEntity
import io.github.mangi.eta.data.db.ConversationStateEntity
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.*
import io.github.mangi.eta.data.repository.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EtaPortableBackupTest {
    private val context = RuntimeEnvironment.getApplication() as Context
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    @Before fun setup() = runBlocking {
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        SettingsDataStore.init(context)
        ProviderRepository.init(context)
        AgentMemoryRepository.init(context)
        CharacterRepository.initialize(context)
        McpServerRepository.init(context)
        SettingsDataStore.updateSettings { Settings() }
        SettingsDataStore.setSpeechSettings(SpeechSettings())
        SettingsDataStore.setWebToolsSettings(WebToolsSettings())
        SettingsDataStore.setSubagentSettings(SubagentSettings())
        SettingsDataStore.setConversationTitleSettings(ConversationTitleSettings())
        SettingsDataStore.setAssistantOverlaySettings(AssistantOverlaySettings())
        SettingsDataStore.setImageGenSettings(ImageGenSettings())
        File(context.filesDir, "backup-compat").deleteRecursively()
        TerminalRuntime.initialize(context)
        SubagentProfileCatalog.defaultAgentsDir().deleteRecursively()
        SkillRuntime.skillsRoot(context).deleteRecursively()
        File(context.filesDir, ".eta-skill-installer").deleteRecursively()
        SkillRuntime::class.java.getDeclaredField("sharedIndexService").apply { isAccessible = true }.set(null, null)
        Unit
    }

    @After fun cleanup() { EtaDatabase.closeForTests() }

    private class Keys(var value: ImageGenCredentials = ImageGenCredentials()) : EtaPortableImageCredentials {
        val writes = mutableListOf<ImageGenCredentials>()
        override suspend fun read(context: Context) = value
        override suspend fun write(context: Context, credentials: ImageGenCredentials) {
            writes += credentials
            value = credentials
        }
    }

    @Test fun encryptedPackageRejectsWrongPasswordTruncationAndTampering() = runBlocking {
        val output = ByteArrayOutputStream()
        EtaPortableBackup.export(context, output, setOf(EtaPortablePart.IMAGEGEN), "fixture-password")
        val bytes = output.toByteArray()
        assertTrue(runCatching { EtaPortableBackup.inspect(context,
            ByteArrayInputStream(bytes), "wrong-password").close() }.isFailure)
        for (removed in listOf(1, 16, 32)) {
            assertTrue(runCatching { EtaPortableBackup.inspect(context,
                ByteArrayInputStream(bytes.copyOf(bytes.size - removed)), "fixture-password").close() }.isFailure)
        }
        val corrupt = bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        assertTrue(runCatching { EtaPortableBackup.inspect(context,
            ByteArrayInputStream(corrupt), "fixture-password").close() }.isFailure)
        assertTrue(runCatching { EtaPortableBackup.export(context, ByteArrayOutputStream(),
            setOf(EtaPortablePart.IMAGEGEN)) }.isFailure)
    }

    @Test fun allSixCategoriesCanRoundTripAndLegacyJsonRemainsIndependent() = runBlocking {
        val output = ByteArrayOutputStream()
        val manifest = EtaPortableBackup.export(context, output, EtaPortableBackup.allParts, "fixture-password")
        assertEquals(EtaPortableBackup.allParts, manifest.parts)
        EtaPortableBackup.inspect(context, ByteArrayInputStream(output.toByteArray()), "fixture-password").use { staged ->
            var committed = false
            EtaPortableBackup.restore(context, staged, EtaPortableBackup.allParts,
                onDataCommitted = { committed = true }, imageCredentials = Keys())
            assertTrue(committed)
        }
        val oldJson = json.encodeToString(EtaBackupDocument(exportedAt = 0, memoryMd = "legacy JSON"))
        EtaBackupRepository.import(context, ByteArrayInputStream(oldJson.toByteArray()))
        assertEquals("legacy JSON", AgentMemoryRepository.snapshot().content)
    }

    @Test fun nonemptySixCategoryRoundTripRestoresUserSkillsProfilesSettingsAndData() = runBlocking {
        ProviderRepository.addProvider(OpenAiCompatibleProviderSetting(id = "portable-api", name = "gateway",
            baseUrl = "https://gateway.example/v1", apiKey = "fixture-key",
            models = listOf(Model(id = "portable-model", modelId = "test-model", displayName = "model"))))
        SettingsDataStore.setSelection("portable-api", "portable-model")
        AgentMemoryRepository.replaceAll("exported-memory")
        val dao = EtaDatabase.get(context).conversationDao()
        dao.replaceAll(
            conversations = listOf(ConversationEntity("portable-chat", "chat", true, createdAt = 1, updatedAt = 2)),
            messages = listOf(ConversationMessageEntity("portable-message", "portable-chat", 0, "user", "saved message")),
            contextCheckpoints = listOf(ConversationContextCheckpointEntity("portable-chat", "[]")),
            state = ConversationStateEntity(selectedConversationId = "portable-chat"),
        )
        SettingsDataStore.setSubagentSettings(SubagentSettings(modelId = "child-model", reasoningEffort = "high"))
        SettingsDataStore.setConversationTitleSettings(ConversationTitleSettings(enabled = false, modelId = "title-model"))
        SettingsDataStore.setSpeechSettings(SpeechSettings(qwenVoice = "Aria"))
        SettingsDataStore.setImageGenSettings(ImageGenSettings(backend = ImageGenBackend.OPENAI_COMPATIBLE,
            openAi = OpenAiImageConfig(model = "test-image", baseUrl = "https://image.example/v1")))
        McpServerRepository.add(McpServerSetting("portable-mcp", "MCP", "https://mcp.example"), "")
        SubagentProfileCatalog.saveCustomProfile("portable-agent", "custom agent", "custom prompt")
        installUserSkill("portable-skill", "Portable skill.")
        val index = SkillRuntime.createIndexService(context)
        index.setSkillEnabled("skill-creator", false)
        val output = ByteArrayOutputStream()
        EtaPortableBackup.export(context, output, EtaPortableBackup.allParts, "fixture-password")
        assertTrue(index.deleteSkill("portable-skill"))
        SubagentProfileCatalog.deleteCustomProfile("portable-agent")
        McpServerRepository.delete("portable-mcp")
        SettingsDataStore.setSubagentSettings(SubagentSettings())
        SettingsDataStore.setConversationTitleSettings(ConversationTitleSettings())
        SettingsDataStore.setSpeechSettings(SpeechSettings())
        SettingsDataStore.setImageGenSettings(ImageGenSettings())
        AgentMemoryRepository.replaceAll("changed")
        EtaPortableBackup.inspect(context, ByteArrayInputStream(output.toByteArray()), "fixture-password").use { staged ->
            EtaPortableBackup.restore(context, staged, EtaPortableBackup.allParts, imageCredentials = Keys())
        }
        assertEquals("fixture-key", ProviderRepository.providerById("portable-api")?.apiKey)
        assertEquals("saved message", dao.messages().single().content)
        assertEquals("exported-memory", AgentMemoryRepository.snapshot().content)
        assertEquals("child-model", SettingsDataStore.subagentSettings().modelId)
        assertFalse(SettingsDataStore.conversationTitleSettings().enabled)
        assertEquals("Aria", SettingsDataStore.speechSettings().qwenVoice)
        assertEquals("test-image", SettingsDataStore.imageGenSettings().openAi.model)
        assertFalse(SettingsDataStore.imageGenSettings().enabled)
        assertEquals("portable-agent", SubagentProfileCatalog.listCustom().single().name)
        assertEquals("https://mcp.example", McpServerRepository.servers().single().url)
        val skills = index.listSkillsForManagement(forceRefresh = true)
        assertTrue(skills.single { it.id == "portable-skill" }.enabled)
        assertEquals(USER_SKILL_SOURCE, skills.single { it.id == "portable-skill" }.source)
        assertFalse(skills.single { it.id == "skill-creator" }.enabled)
    }

    @Test fun mcpConflictPreflightDoesNotChangeEarlierSettingsOrExistingAuthorization() = runBlocking {
        val server = McpServerSetting(id = "existing", name = "original", url = "https://mcp.example")
        McpServerRepository.add(server, "")
        val prefs = json.encodeToString(EtaPortablePreferences(Settings(memoryEnabled = false), SpeechSettings(),
            WebToolsSettings(), SubagentSettings()))
        val mcp = json.encodeToString(listOf(EtaPortableMcpServer(server.copy(name = "incoming"), "")))
        EtaPortableBackup.inspect(context, ByteArrayInputStream(archive(setOf(EtaPortablePart.SETTINGS, EtaPortablePart.MCP),
            mapOf("settings/config.json" to prefs, "mcp/servers.json" to mcp)))).use { staged ->
            assertTrue(runCatching { EtaPortableBackup.restore(context, staged,
                setOf(EtaPortablePart.SETTINGS, EtaPortablePart.MCP)) }.isFailure)
        }
        assertTrue(SettingsDataStore.settings().memoryEnabled)
        assertEquals("original", McpServerRepository.serverById(server.id)?.name)
    }

    @Test fun blankMcpIdIsRejectedBeforeSettingsOrSecretWrites() = runBlocking {
        val prefs = json.encodeToString(EtaPortablePreferences(Settings(memoryEnabled = false), SpeechSettings(),
            WebToolsSettings(), SubagentSettings()))
        val mcp = json.encodeToString(listOf(EtaPortableMcpServer(
            McpServerSetting(id = "", name = "invalid", url = "https://mcp.example"), "must-not-store")))
        EtaPortableBackup.inspect(context, ByteArrayInputStream(archive(setOf(EtaPortablePart.SETTINGS, EtaPortablePart.MCP),
            mapOf("settings/config.json" to prefs, "mcp/servers.json" to mcp)))).use { staged ->
            assertTrue(runCatching { EtaPortableBackup.restore(context, staged, staged.manifest.parts) }.isFailure)
        }
        assertTrue(SettingsDataStore.settings().memoryEnabled)
        assertTrue(McpServerRepository.servers().isEmpty())
    }

    @Test fun dataWriteFailureRollsBackEarlierSettingsImageAndMcpCategories() = runBlocking {
        val character = CharacterRepository.create(CharacterCardCodec.create("rollback"))
        val oldSettings = Settings(memoryEnabled = true)
        val oldImages = ImageGenSettings(enabled = true, openAi = OpenAiImageConfig(baseUrl = "https://old.example/v1"))
        SettingsDataStore.updateSettings { oldSettings }
        SettingsDataStore.setImageGenSettings(oldImages)
        val keys = Keys(ImageGenCredentials(openAiApiKey = "old-key"))
        val blocker = File(context.filesDir, "roleplay/${character.id}/memory")
        check(blocker.parentFile!!.mkdirs() || blocker.parentFile!!.isDirectory)
        blocker.writeText("prevents memory directory creation")
        SubagentProfileCatalog.saveCustomProfile("rollback-added-agent", "added", "new prompt")
        installUserSkill("rollback-added-skill", "Added skill.")
        val skillOutput = ByteArrayOutputStream()
        EtaPortableBackup.export(context, skillOutput, setOf(EtaPortablePart.SKILLS))
        val skillPayloads = EtaPortableBackup.inspect(context, ByteArrayInputStream(skillOutput.toByteArray())).use { staged ->
            staged.manifest.entries.associate { it.name to staged.file(it.name).readBytes() }
        }
        assertTrue(SkillRuntime.createIndexService(context).deleteSkill("rollback-added-skill"))
        SubagentProfileCatalog.deleteCustomProfile("rollback-added-agent")
        val prefs = json.encodeToString(EtaPortablePreferences(Settings(memoryEnabled = false), SpeechSettings(),
            WebToolsSettings(), SubagentSettings()))
        val images = json.encodeToString(EtaPortableImageSettings(settings = ImageGenSettings(
            openAi = OpenAiImageConfig(baseUrl = "https://new.example/v1"))))
        val mcp = json.encodeToString(listOf(EtaPortableMcpServer(
            McpServerSetting(id = "added-during-restore", name = "new", url = "https://new-mcp.example"), "")))
        val data = json.encodeToString(EtaBackupDocument(exportedAt = 0, memoryMd = "incoming",
            roleplay = CharacterBackupData(characters = listOf(requireNotNull(EtaDatabase.get(context).characterDao().character(character.id))),
                assets = listOf(CharacterBackupAsset(character.id, memoryMd = "incoming")))))
        val parts = EtaPortableBackup.allParts
        var committed = false
        try {
            val contents = mapOf(
                "settings/config.json" to prefs.toByteArray(), "imagegen/config.json" to images.toByteArray(),
                "mcp/servers.json" to mcp.toByteArray(), "data/legacy.json" to data.toByteArray(),
                "subagents/rollback-added-agent.md" to subagentMarkdown("rollback-added-agent", "added", "new prompt").toByteArray(),
            ) + skillPayloads
            EtaPortableBackup.inspect(context, ByteArrayInputStream(archiveBytes(parts, contents, 2))).use { staged ->
                assertTrue(runCatching {
                    EtaPortableBackup.restore(context, staged, parts, onDataCommitted = { committed = true }, imageCredentials = keys)
                }.isFailure)
            }
            assertTrue("image credentials must have been cleared before the DATA failure", keys.writes.isNotEmpty())
            assertFalse(committed)
            assertTrue(SettingsDataStore.settings().memoryEnabled)
            assertEquals(oldImages, SettingsDataStore.imageGenSettings())
            assertEquals("old-key", keys.value.openAiApiKey)
            assertNull(McpServerRepository.serverById("added-during-restore"))
            assertTrue(SubagentProfileCatalog.listCustom().none { it.name == "rollback-added-agent" })
            assertTrue(SkillRuntime.createIndexService(context).listSkillsForManagement(forceRefresh = true)
                .none { it.id == "rollback-added-skill" })
            assertFalse(File(context.filesDir, "backup-compat/preferences.json").exists())
        } finally {
            blocker.delete()
            CharacterMemoryRepository.discard(context, character.id)
        }
    }

    @Test fun legacyMultipleImageProfilesAreRetainedWithoutChangingOfficialSettingsOrCredentials() = runBlocking {
        val raw = """{"profiles":[{"profileId":"one","source":"openai_api","model":"first","credentialId":"old-slot"},{"profileId":"two","source":"codex_subscription","accountId":"old-account"}],"selectedId":"two"}"""
        val original = ImageGenSettings(enabled = true, backend = ImageGenBackend.XAI)
        SettingsDataStore.setImageGenSettings(original)
        val keys = Keys(ImageGenCredentials(openAiApiKey = "local-fixture"))
        EtaPortableBackup.inspect(context, ByteArrayInputStream(archive(
            setOf(EtaPortablePart.IMAGEGEN), mapOf("imagegen/config.json" to raw)))).use { staged ->
            assertTrue(staged.notices.any { it.contains("未启用") })
            EtaPortableBackup.restore(context, staged, setOf(EtaPortablePart.IMAGEGEN), imageCredentials = keys)
        }
        assertEquals(original, SettingsDataStore.imageGenSettings())
        assertEquals("local-fixture", keys.value.openAiApiKey)
        assertTrue(keys.writes.isEmpty())
        val output = ByteArrayOutputStream()
        EtaPortableBackup.export(context, output, setOf(EtaPortablePart.IMAGEGEN), "fixture-password")
        EtaPortableBackup.inspect(context, ByteArrayInputStream(output.toByteArray()), "fixture-password").use { staged ->
            val wrapped = json.decodeFromString<EtaPortableImageSettings>(staged.file("imagegen/config.json").readText())
            assertEquals(json.parseToJsonElement(raw), wrapped.legacy)
            assertEquals(2, staged.manifest.version)
        }
    }

    @Test fun officialImageRestoreCannotReuseLocalKeyOrProviderLinkAtImportedEndpoint() = runBlocking {
        val incoming = ImageGenSettings(enabled = true, backend = ImageGenBackend.OPENAI_COMPATIBLE,
            openAi = OpenAiImageConfig(linkedProviderId = "same-local-id", baseUrl = "https://new.example/v1"))
        val keys = Keys(ImageGenCredentials(openAiApiKey = "old-host-key", geminiApiKey = "other-key"))
        val wrapped = EtaPortableImageSettings(settings = incoming)
        EtaPortableBackup.inspect(context, ByteArrayInputStream(archive(setOf(EtaPortablePart.IMAGEGEN),
            mapOf("imagegen/config.json" to json.encodeToString(wrapped)), 2))).use { staged ->
            EtaPortableBackup.restore(context, staged, setOf(EtaPortablePart.IMAGEGEN), imageCredentials = keys)
        }
        val current = SettingsDataStore.imageGenSettings()
        assertFalse(current.enabled)
        assertEquals("https://new.example/v1", current.openAi.baseUrl)
        assertEquals(ImageGenSettings.STANDALONE_LINK_ID, current.openAi.linkedProviderId)
        assertEquals(ImageGenSettings.STANDALONE_LINK_ID, current.gemini.linkedProviderId)
        assertEquals("", keys.value.openAiApiKey)
        assertEquals("", keys.value.geminiApiKey)
        assertEquals(1, keys.writes.size)
    }

    @Test fun cancelledRestoreRollsBackImageAddressesBeforeRestoringCredentials() = runBlocking {
        val old = ImageGenSettings(enabled = true, openAi = OpenAiImageConfig(baseUrl = "https://old.example/v1"))
        SettingsDataStore.setImageGenSettings(old)
        val oldKeys = ImageGenCredentials(openAiApiKey = "old-host-key")
        val keys = object : EtaPortableImageCredentials {
            var value = oldKeys
            override suspend fun read(context: Context) = value
            override suspend fun write(context: Context, credentials: ImageGenCredentials) {
                if (credentials.openAiApiKey.isNotBlank()) assertEquals(old, SettingsDataStore.imageGenSettings())
                value = credentials
            }
        }
        val wrapped = EtaPortableImageSettings(settings = ImageGenSettings(
            openAi = OpenAiImageConfig(baseUrl = "https://new.example/v1")))
        val parts = setOf(EtaPortablePart.IMAGEGEN, EtaPortablePart.DATA)
        val data = json.encodeToString(EtaBackupDocument(exportedAt = 0))
        EtaPortableBackup.inspect(context, ByteArrayInputStream(archive(parts,
            mapOf("imagegen/config.json" to json.encodeToString(wrapped), "data/legacy.json" to data), 2))).use { staged ->
            val failure = runCatching {
                EtaPortableBackup.restore(context, staged, parts, imageCredentials = object : EtaPortableImageCredentials {
                    override suspend fun read(context: Context) = keys.read(context)
                    override suspend fun write(context: Context, credentials: ImageGenCredentials) {
                        keys.write(context, credentials)
                        if (credentials.openAiApiKey.isEmpty()) throw CancellationException("cancel before settings write")
                    }
                })
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
        }
        assertEquals(old, SettingsDataStore.imageGenSettings())
        assertEquals("old-host-key", keys.value.openAiApiKey)
    }

    @Test fun legacyRetiredSettingsRemainExportableWhileOfficialSettingsAreRestored() = runBlocking {
        val payload = """{"app":{"memoryEnabled":false,"autoConversationTitle":false},"speech":{},"webTools":{},"subagents":{"modelId":"child","modelPriority":["one","two"]},"compaction":{"modelId":"summary","prompt":"keep all"}}"""
        EtaPortableBackup.inspect(context, ByteArrayInputStream(archive(setOf(EtaPortablePart.SETTINGS),
            mapOf("settings/config.json" to payload)))).use { staged ->
            assertTrue(staged.notices.isNotEmpty())
            EtaPortableBackup.restore(context, staged, setOf(EtaPortablePart.SETTINGS))
        }
        assertFalse(SettingsDataStore.settings().memoryEnabled)
        assertEquals("child", SettingsDataStore.subagentSettings().modelId)
        assertFalse(SettingsDataStore.conversationTitleSettings().enabled)
        val output = ByteArrayOutputStream()
        EtaPortableBackup.export(context, output, setOf(EtaPortablePart.SETTINGS), "fixture-password")
        EtaPortableBackup.inspect(context, ByteArrayInputStream(output.toByteArray()), "fixture-password").use { staged ->
            val restored = json.decodeFromString<EtaPortablePreferences>(staged.file("settings/config.json").readText())
            assertEquals(json.parseToJsonElement(payload), restored.legacySettings)
        }
    }

    @Test fun malformedLaterCategoryIsRejectedBeforeEarlierSettingsChange() = runBlocking {
        val prefs = json.encodeToString(EtaPortablePreferences(Settings(memoryEnabled = false), SpeechSettings(),
            WebToolsSettings(), SubagentSettings()))
        assertTrue(runCatching {
            EtaPortableBackup.inspect(context, ByteArrayInputStream(archive(setOf(EtaPortablePart.SETTINGS, EtaPortablePart.IMAGEGEN),
                mapOf("settings/config.json" to prefs, "imagegen/config.json" to "{}")))).use { staged ->
                EtaPortableBackup.restore(context, staged, setOf(EtaPortablePart.SETTINGS, EtaPortablePart.IMAGEGEN))
            }
        }.isFailure)
        assertTrue(SettingsDataStore.settings().memoryEnabled)
    }

    @Test fun legacySkillWithoutFrontmatterCanRoundTripWithoutChangingTheOriginal() = runBlocking {
        val root = File(SkillRuntime.skillsRoot(context), "legacy-entry").also { check(it.mkdirs()) }
        val markdown = "# Legacy instruction\n\nKeep the user workflow.\n"
        File(root, "SKILL.md").writeText(markdown)
        File(root, "references").mkdirs()
        File(root, "references/example.txt").writeText("legacy reference")
        val index = SkillRuntime.createIndexService(context)
        assertTrue(index.listSkillsForManagement(forceRefresh = true).any { it.id == "legacy-entry" && it.installed })
        index.setSkillEnabled("legacy-entry", false)
        val bytes = ByteArrayOutputStream()
        EtaPortableBackup.export(context, bytes, setOf(EtaPortablePart.SKILLS))
        assertEquals(markdown, File(root, "SKILL.md").readText())
        assertTrue(index.deleteSkill("legacy-entry"))
        EtaPortableBackup.inspect(context, ByteArrayInputStream(bytes.toByteArray())).use { staged ->
            EtaPortableBackup.restore(context, staged, staged.manifest.parts)
        }
        val restored = index.listSkillsForManagement(forceRefresh = true).single { it.id == "legacy-entry" }
        assertFalse(restored.enabled)
        assertTrue(File(restored.skillFilePath).readText().contains(markdown.trim()))
        assertEquals("legacy reference", File(restored.rootPath, "references/example.txt").readText())
    }

    @Test fun legacySkillNameNormalizationPreservesMetadataAndBody() = runBlocking {
        val root = File(SkillRuntime.skillsRoot(context), "legacy-named").also { check(it.mkdirs()) }
        val markdown = "---\nname: Legacy_Name\ndescription: Legacy fixture.\ncompatibility: network required\nmetadata:\n  model: fixture-model\n  reasoning: high\n---\n\n# Keep body\n"
        File(root, "SKILL.md").writeText(markdown)
        val index = SkillRuntime.createIndexService(context)
        val original = index.listSkillsForManagement(forceRefresh = true).single { it.id == "legacy-name" }
        val bytes = ByteArrayOutputStream()
        EtaPortableBackup.export(context, bytes, setOf(EtaPortablePart.SKILLS))
        assertEquals(markdown, File(root, "SKILL.md").readText())
        assertTrue(index.deleteSkill(original.id))
        EtaPortableBackup.inspect(context, ByteArrayInputStream(bytes.toByteArray())).use { staged ->
            EtaPortableBackup.restore(context, staged, staged.manifest.parts)
        }
        val restored = index.listSkillsForManagement(forceRefresh = true).single { it.id == original.id }
        assertEquals(original.compatibility, restored.compatibility)
        assertEquals(original.metadata, restored.metadata)
        assertTrue(File(restored.skillFilePath).readText().endsWith("# Keep body\n"))
    }

    private fun subagentMarkdown(name: String, description: String, body: String): String =
        listOf("---", "name: $name", "description: $description", "---", "", body).joinToString("\n")

    private fun installUserSkill(id: String, description: String) {
        val markdown = listOf("---", "name: $id", "description: $description", "---", "", "# $id").joinToString("\n")
        val zipBytes = ByteArrayOutputStream().use { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("skills/$id/SKILL.md"))
                zip.write(markdown.toByteArray())
                zip.closeEntry()
            }
            out.toByteArray()
        }
        val result = SkillRuntime.createPackageInstaller(context)
            .installRepositoryZip({ ByteArrayInputStream(zipBytes) }, listOf(id))
        assertTrue("unexpected skill install result: $result", result is SkillInstallResult.Success)
    }

    private fun archive(parts: Set<EtaPortablePart>, contents: Map<String, String>, version: Int = 1): ByteArray {
        return archiveBytes(parts, contents.mapValues { it.value.toByteArray() }, version)
    }

    private fun archiveBytes(parts: Set<EtaPortablePart>, contents: Map<String, ByteArray>, version: Int = 1): ByteArray {
        val entries = contents.map { (name, bytes) ->
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val part = when (name.substringBefore('/')) {
                "data" -> EtaPortablePart.DATA
                "settings" -> EtaPortablePart.SETTINGS
                "imagegen" -> EtaPortablePart.IMAGEGEN
                "mcp" -> EtaPortablePart.MCP
                "skills" -> EtaPortablePart.SKILLS
                "subagents" -> EtaPortablePart.SUBAGENTS
                else -> error("unexpected test category")
            }
            EtaPortableEntry(name, part, bytes.size.toLong(), digest)
        }
        val output = ByteArrayOutputStream()
        output.write("ETAZIP2".toByteArray())
        ZipOutputStream(output).use { zip ->
            contents.forEach { (name, raw) ->
                zip.putNextEntry(ZipEntry(name)); zip.write(raw); zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(json.encodeToString(EtaPortableManifest(version = version, exportedAt = 0, parts = parts, entries = entries)).toByteArray())
            zip.closeEntry()
        }
        return output.toByteArray()
    }
}
