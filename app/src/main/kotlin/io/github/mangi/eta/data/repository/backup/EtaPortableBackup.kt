package io.github.mangi.eta.data.repository.backup

import android.content.Context
import android.util.AtomicFile
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.data.model.ImageGenSettings
import io.github.mangi.eta.data.model.ImageGenCredentials
import io.github.mangi.eta.data.repository.ImageGenSettingsRepository
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.github.mangi.eta.agent.skill.SkillArchiveInspectionResult
import io.github.mangi.eta.agent.skill.SkillInstallResult
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.skill.SkillIndexEntry
import io.github.mangi.eta.agent.skill.SkillParser
import io.github.mangi.eta.agent.skill.USER_SKILL_SOURCE
import io.github.mangi.eta.agent.subagent.SubagentProfileCatalog
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.Settings
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.SubagentSettings
import io.github.mangi.eta.data.model.WebToolsSettings
import io.github.mangi.eta.data.model.ConversationTitleSettings
import io.github.mangi.eta.data.model.AssistantOverlaySettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** A portable container of independently verifiable parts. Codex login pools are NEVER exported. */
@Serializable
internal enum class EtaPortablePart { DATA, SKILLS, SUBAGENTS, SETTINGS, IMAGEGEN, MCP }

@Serializable
internal data class EtaPortableEntry(val name: String, val part: EtaPortablePart, val bytes: Long, val sha256: String)

@Serializable
internal data class EtaPortableManifest(
    val format: String = "eta-portable-backup",
    val version: Int = 2,
    val exportedAt: Long,
    val parts: Set<EtaPortablePart>,
    val entries: List<EtaPortableEntry>,
)

@Serializable
internal data class EtaPortableSkillState(val id: String, val enabled: Boolean, val source: String)

@Serializable
internal data class EtaPortableMcpServer(val setting: McpServerSetting, val bearer: String)

@Serializable
internal data class EtaPortablePreferences(
    val app: Settings,
    val speech: SpeechSettings,
    val webTools: WebToolsSettings,
    val subagents: SubagentSettings,
    val compaction: JsonElement? = null,
    val conversationTitle: ConversationTitleSettings? = null,
    val assistantOverlay: AssistantOverlaySettings? = null,
    val legacyApp: JsonObject? = null,
    val legacySettings: JsonObject? = null,
)

@Serializable
internal data class EtaPortableImageSettings(
    val format: String = "eta-image-settings",
    val version: Int = 2,
    val settings: ImageGenSettings? = null,
    val legacy: JsonObject? = null,
)

internal interface EtaPortableImageCredentials {
    suspend fun read(context: Context): ImageGenCredentials
    suspend fun write(context: Context, credentials: ImageGenCredentials)
}

private object DeviceImageCredentials : EtaPortableImageCredentials {
    override suspend fun read(context: Context) = ImageGenSettingsRepository.credentials(context)
    override suspend fun write(context: Context, credentials: ImageGenCredentials) =
        ImageGenSettingsRepository.saveCredentials(context, credentials)
}

internal object EtaPortableBackup {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val magicPlain = "ETAZIP2".toByteArray(Charsets.US_ASCII)
    private val magicLocked = "ETAPKG2".toByteArray(Charsets.US_ASCII)
    private const val MAX_ENTRIES = 4096
    private const val MAX_BYTES = 2_000_000_000L

    val allParts: Set<EtaPortablePart> = EtaPortablePart.entries.toSet()

    /** Sensitive categories and preserved legacy metadata use portable password encryption. */
    suspend fun export(
        context: Context,
        output: OutputStream,
        parts: Set<EtaPortablePart>,
        password: String? = null,
    ): EtaPortableManifest = withContext(Dispatchers.IO) {
        require(parts.isNotEmpty()) { "请选择至少一项备份内容" }
        require(parts.none { it in setOf(EtaPortablePart.DATA, EtaPortablePart.SETTINGS, EtaPortablePart.MCP, EtaPortablePart.IMAGEGEN) } || !password.isNullOrBlank()) {
            "包含对话、设置、生图或 MCP 的备份必须设置加密密码"
        }
        val app = context.applicationContext
        val manifestEntries = mutableListOf<EtaPortableEntry>()
        val stream = encryptedOutput(output, password)
        val tempSkillZip = File(app.cacheDir, "eta-skill-pack-${UUID.randomUUID()}.zip")
        val retainedPreferences = if (EtaPortablePart.SETTINGS in parts) legacyPreferences(app) else null
        try {
            ZipOutputStream(stream).use { zip ->
                suspend fun dataEntry(name: String, part: EtaPortablePart, write: suspend (OutputStream) -> Unit) {
                    val md = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    zip.putNextEntry(ZipEntry(name))
                    val sink = object : FilterOutputStream(zip) {
                        override fun write(b: Int) {
                            out.write(b); md.update(b.toByte()); size++
                        }
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            out.write(b, off, len); md.update(b, off, len); size += len
                        }
                        override fun close() { flush() } // never close the containing ZIP entry
                    }
                    write(sink)
                    sink.flush()
                    zip.closeEntry()
                    manifestEntries += EtaPortableEntry(name, part, size, md.digest().hex())
                }
                suspend fun bytesEntry(name: String, part: EtaPortablePart, data: ByteArray) =
                    dataEntry(name, part) { it.write(data) }

                if (EtaPortablePart.DATA in parts) {
                    dataEntry("data/legacy.json", EtaPortablePart.DATA) { EtaBackupRepository.export(app, it, excludeCodexSubscription = true) }
                }
                if (EtaPortablePart.SETTINGS in parts) {
                    val prefs = EtaPortablePreferences(
                        app = SettingsDataStore.settings(),
                        speech = SettingsDataStore.speechSettings(),
                        webTools = SettingsDataStore.webToolsSettings(),
                        subagents = SettingsDataStore.subagentSettings(),
                        compaction = retainedPreferences?.compaction,
                        conversationTitle = SettingsDataStore.conversationTitleSettings(),
                        assistantOverlay = SettingsDataStore.assistantOverlaySettings(),
                        legacyApp = retainedPreferences?.legacyApp,
                        legacySettings = retainedPreferences?.legacySettings,
                    )
                    bytesEntry("settings/config.json", EtaPortablePart.SETTINGS, json.encodeToString(prefs).toByteArray())
                }
                if (EtaPortablePart.IMAGEGEN in parts) {
                    bytesEntry("imagegen/config.json", EtaPortablePart.IMAGEGEN,
                        json.encodeToString(EtaPortableImageSettings(
                            settings = SettingsDataStore.imageGenSettings(),
                            legacy = readLegacyImageMetadata(app),
                        )).toByteArray())
                }
                if (EtaPortablePart.MCP in parts) {
                    val servers = McpServerRepository.servers().map { server ->
                        EtaPortableMcpServer(server, McpServerRepository.bearerToken(server.id).orEmpty())
                    }
                    bytesEntry("mcp/servers.json", EtaPortablePart.MCP,
                        json.encodeToString(servers).toByteArray())
                }
                if (EtaPortablePart.SKILLS in parts) {
                    val entries = SkillRuntime.createIndexService(app).listSkillsForManagement(forceRefresh = true)
                    val states = entries.map { EtaPortableSkillState(it.id, it.enabled, it.source) }
                    bytesEntry("skills/states.json", EtaPortablePart.SKILLS, json.encodeToString(states).toByteArray())
                    val userSkills = entries.filter { it.installed && it.source == USER_SKILL_SOURCE }
                    if (userSkills.isNotEmpty()) {
                        ZipOutputStream(tempSkillZip.outputStream().buffered()).use { inner ->
                            userSkills.forEach { entry ->
                                require(entry.id.length in 1..64 && entry.id.matches(Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$"))) {
                                    "旧 Skill ID 不符合当前安装规范，无法生成可恢复备份：${entry.id}"
                                }
                                val root = File(entry.rootPath).canonicalFile.toPath()
                                require(Files.isDirectory(root) && !Files.isSymbolicLink(root)) { "Skill 路径不可读" }
                                File(entry.rootPath).walkTopDown()
                                    .onEnter { dir -> dir.name != ".git" && !Files.isSymbolicLink(dir.toPath()) }
                                    .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
                                    .forEach { file ->
                                        val rel = root.relativize(file.canonicalFile.toPath()).toString().replace('\\', '/')
                                        require(!rel.startsWith("../") && rel.isNotEmpty()) { "Skill 文件越界" }
                                        inner.putNextEntry(ZipEntry("skills/${entry.id}/$rel"))
                                        if (rel == "SKILL.md") inner.write(portableSkillMarkdown(entry, file))
                                        else file.inputStream().use { it.copyTo(inner) }
                                        inner.closeEntry()
                                    }
                            }
                        }
                        dataEntry("skills/user-skills.zip", EtaPortablePart.SKILLS) {
                            tempSkillZip.inputStream().use { input -> input.copyTo(it) }
                        }
                    }
                }
                if (EtaPortablePart.SUBAGENTS in parts) {
                    val profiles = SubagentProfileCatalog.listCustom()
                    for (profile in profiles) {
                        require(SubagentProfileCatalog.isValidName(profile.name)) { "无效的子代理名字" }
                        dataEntry("subagents/${profile.name}.md", EtaPortablePart.SUBAGENTS) {
                            File(requireNotNull(profile.filePath)).inputStream().use { file -> file.copyTo(it) }
                        }
                    }
                }
                val manifest = EtaPortableManifest(
                    exportedAt = System.currentTimeMillis(), parts = parts, entries = manifestEntries,
                )
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(json.encodeToString(manifest).toByteArray())
                zip.closeEntry()
                manifest
            }
        } finally {
            tempSkillZip.delete()
        }
    }

    private fun portableSkillMarkdown(entry: SkillIndexEntry, file: File): ByteArray {
        val raw = file.readText()
        val parsed = requireNotNull(SkillParser.parseSkillFile(file)) { "Skill 正文不可读" }
        val description = parsed.frontmatter["description"].orEmpty()
        val hasStrictHeader = raw.startsWith("---\n") || raw.startsWith("---\r\n")
        if (hasStrictHeader && parsed.frontmatter["name"] == entry.id && description.isNotBlank() && description.length <= 1024) {
            return file.readBytes()
        }
        // Runtime accepts legacy markdown that the official ZIP installer cannot import.
        // Canonicalize only identity/description in the portable copy; preserve all other metadata.
        val portableDescription = description.ifBlank { "旧版 Skill：${entry.id}" }.take(1024)
        val header = Regex("\\A---\\r?\\n([\\s\\S]*?)\\r?\\n---(?=\\r?\\n|$)").find(raw)
        val retainedLines = mutableListOf<String>()
        var replacingField = false
        header?.groupValues?.get(1)?.lines()?.forEach { line ->
            if (line.startsWith("name:") || line.startsWith("description:")) replacingField = true
            else if (!replacingField || line.isNotBlank() && !line.first().isWhitespace()) {
                replacingField = false
                retainedLines += line
            }
        }
        val remainder = if (header == null) "\n\n$raw" else raw.substring(header.range.last + 1)
        return buildString {
            append("---\nname: ${entry.id}\ndescription: ${json.encodeToString(portableDescription)}\n")
            retainedLines.forEach { append(it).append('\n') }
            append("---").append(remainder)
        }.toByteArray()
    }

    internal class Staged internal constructor(val manifest: EtaPortableManifest, val root: File) : AutoCloseable {
        val notices: List<String> = buildList {
                if (EtaPortablePart.IMAGEGEN in manifest.parts &&
                    readImageSettings(file("imagegen/config.json").readText()).legacy != null) {
                    add("旧版生图配置仅保留为可再次导出的兼容资料，未启用；请在 AI 生图页面配置。")
                }
                if (EtaPortablePart.IMAGEGEN in manifest.parts &&
                    readImageSettings(file("imagegen/config.json").readText()).settings != null) {
                    add("生图设置恢复后保持停用，原生图密钥和提供商关联会清除；请重新配置授权。")
                }
                if (EtaPortablePart.SETTINGS in manifest.parts) {
                    val raw = json.parseToJsonElement(file("settings/config.json").readText()).jsonObject
                    if (raw["compaction"]?.let { it != JsonNull } == true || raw["legacySettings"]?.let { it != JsonNull } == true || raw["app"]?.jsonObject?.containsKey("autoConversationTitle") == true) {
                        add("旧版专属设置仅保留在备份兼容资料中；应用行为采用官方设置。")
                    }
                }
            }
        fun file(path: String): File = File(root, path)
        override fun close() { root.deleteRecursively() }
    }

    /** Fully read and verify every entry before ANY restore can begin. */
    fun inspect(context: Context, input: InputStream, password: String? = null): Staged {
        val root = File(context.cacheDir, "eta-import-${UUID.randomUUID()}")
        check(root.mkdir()) { "无法创建私有校验目录" }
        try {
            val present = linkedMapOf<String, EtaPortableEntry>()
            val names = mutableSetOf<String>()
            var total = 0L
            var count = 0
            var manifest: EtaPortableManifest? = null
            val decoded = encryptedInput(input, password)
            ZipInputStream(decoded).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    count++
                    require(count <= MAX_ENTRIES) { "备份包含过多文件" }
                    require(!entry.isDirectory) { "不允许目录条目" }
                    val name = entry.name
                    val segments = name.split('/')
                    require(segments.all { it.isNotBlank() && it != "." && it != ".." && !it.contains('\\') && !it.contains(':') }) {
                        "备份中存在不安全路径"
                    }
                    require(names.add(name)) { "备份中存在重复条目" }
                    val destination = File(root, name)
                    require(destination.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()) && destination != root) { "备份路径越界" }
                    checkNotNull(destination.parentFile).mkdirs()
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    destination.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val n = zip.read(buffer)
                            if (n < 0) break
                            size += n
                            total += n
                            require(total <= MAX_BYTES) { "解压数据超过安全上限" }
                            output.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                        }
                    }
                    if (name == "manifest.json") {
                        require(size <= 1_000_000L) { "备份目录清单过大" }
                        manifest = json.decodeFromString<EtaPortableManifest>(destination.readText())
                    } else {
                        present[name] = EtaPortableEntry(name, partFromPath(name), size, digest.digest().hex())
                    }
                    zip.closeEntry()
                }
                // ZIP iteration ends before the central directory. Consume the cipher to EOF so
                // streaming GCM implementations must authenticate their final tag before restore.
                val tail = ByteArray(16 * 1024)
                var trailingBytes = 0L
                while (true) {
                    val read = decoded.read(tail)
                    if (read < 0) break
                    trailingBytes += read
                    require(trailingBytes <= MAX_BYTES) { "备份尾部超过安全上限" }
                }
            }
            val checked = requireNotNull(manifest) { "备份缺少校验清单" }
            require(checked.format == "eta-portable-backup" && checked.version in 1..2) { "备份版本不受支持" }
            require(checked.entries.map { it.name }.distinct().size == checked.entries.size) { "备份目录清单重复" }
            require(checked.entries.associateBy { it.name } == present) { "备份完整性校验失败" }
            require(present.values.all { it.part in checked.parts }) { "备份分类与内容不匹配" }
            val required = mapOf(
                EtaPortablePart.DATA to "data/legacy.json",
                EtaPortablePart.SETTINGS to "settings/config.json",
                EtaPortablePart.SKILLS to "skills/states.json",
                EtaPortablePart.IMAGEGEN to "imagegen/config.json",
                EtaPortablePart.MCP to "mcp/servers.json",
            )
            checked.parts.forEach { part ->
                required[part]?.let { requiredPath ->
                    require(requiredPath in present) { "备份缺少必要分类文件：$requiredPath" }
                }
            }
            return Staged(checked, root)
        } catch (failure: Throwable) {
            root.deleteRecursively()
            throw failure
        }
    }

    /** Existing imported Skills are NEVER overwritten. Other categories are restored only when selected. */
    suspend fun restore(
        context: Context,
        staged: Staged,
        selected: Set<EtaPortablePart>,
        onDataCommitted: () -> Unit = {},
        imageCredentials: EtaPortableImageCredentials = DeviceImageCredentials,
    ) = withContext(Dispatchers.IO) {
        require(selected.isNotEmpty() && staged.manifest.parts.containsAll(selected)) { "备份不包含所选分类" }
        val app = context.applicationContext
        if (EtaPortablePart.DATA in selected) {
            staged.file("data/legacy.json").inputStream().use { EtaBackupRepository.inspect(app, it) }
        }
        // Parse all selected categories and check conflicts before mutating any live state.
        val preferences = if (EtaPortablePart.SETTINGS in selected)
            readPreferences(staged.file("settings/config.json").readText()) else null
        val imageSettings = if (EtaPortablePart.IMAGEGEN in selected)
            readImageSettings(staged.file("imagegen/config.json").readText()) else null
        val servers = if (EtaPortablePart.MCP in selected)
            json.decodeFromString<List<EtaPortableMcpServer>>(staged.file("mcp/servers.json").readText()) else emptyList()
        val currentServers = if (servers.isNotEmpty()) McpServerRepository.servers() else emptyList()
        require(servers.all { it.setting.id.isNotBlank() }) { "MCP 备份含无效服务 ID" }
        require(servers.map { it.setting.id }.distinct().size == servers.size &&
            servers.map { it.setting.url.trim() }.distinct().size == servers.size) { "MCP 备份含重复服务" }
        require(servers.none { candidate -> currentServers.any {
            it.id == candidate.setting.id || it.url.trim() == candidate.setting.url.trim()
        } }) { "已有同名或同地址的 MCP 服务，未覆盖原配置" }
        val profiles = if (EtaPortablePart.SUBAGENTS in selected) {
            staged.manifest.entries.filter { it.part == EtaPortablePart.SUBAGENTS }.map { item ->
                val name = item.name.removePrefix("subagents/").removeSuffix(".md")
                require(SubagentProfileCatalog.isValidName(name)) { "非法子代理文件名" }
                require(SubagentProfileCatalog.listCustom().none { it.name == name }) { "已有同名自定义子代理：$name" }
                val parsed = requireNotNull(SubagentProfileCatalog.parseProfileFile(staged.file(item.name))) { "子代理文件无效：$name" }
                require(parsed.name == name) { "子代理文件名与内容不一致" }
                parsed
            }
        } else emptyList()
        val index = if (EtaPortablePart.SKILLS in selected) SkillRuntime.createIndexService(app) else null
        val skillStates = if (index != null)
            json.decodeFromString<List<EtaPortableSkillState>>(staged.file("skills/states.json").readText()) else emptyList()
        val previousSkills = index?.listSkillsForManagement().orEmpty()
        val packageFile = staged.file("skills/user-skills.zip")
        val skillCandidates = if (index != null && packageFile.exists()) {
            when (val inspection = SkillRuntime.createPackageInstaller(app).inspectRepositoryZip({ packageFile.inputStream() })) {
                is SkillArchiveInspectionResult.Success -> inspection.candidates
                is SkillArchiveInspectionResult.Failure -> error(inspection.error.message)
            }.also { candidates ->
                require(candidates.none { candidate -> previousSkills.any { it.id == candidate.id && it.installed } }) {
                    "存在已安装的同名 Skill，未覆盖原内容"
                }
            }
        } else emptyList()
        val previousPreferences = if (preferences != null) currentPreferences() else null
        val previousImages = if (imageSettings?.settings != null) SettingsDataStore.imageGenSettings() else null
        // Credentials are bound to the old endpoint. Never reuse them for imported addresses.
        val previousImageCredentials = if (imageSettings?.settings != null)
            imageCredentials.read(app) else null
        val previousImageMetadata = if (imageSettings != null) readMetadata(app, "imagegen.json") else null
        val previousPreferencesMetadata = if (preferences != null) readMetadata(app, "preferences.json") else null
        val addedProfiles = mutableListOf<String>()
        val addedServers = mutableListOf<String>()
        val addedSkills = mutableListOf<String>()
        var dataCommitted = false
        try {
            if (preferences != null) {
                applyPreferences(preferences)
                writeMetadata(app, "preferences.json", json.encodeToString(preferences))
            }
            if (imageSettings != null) {
                imageSettings.settings?.let {
                    imageCredentials.write(app, ImageGenCredentials())
                    SettingsDataStore.setImageGenSettings(portableImageSettings(it))
                }
                writeMetadata(app, "imagegen.json", imageSettings.legacy?.let { json.encodeToString(it) })
            }
            for (profile in profiles) {
                addedProfiles += profile.name
                SubagentProfileCatalog.saveCustomProfile(profile.name, profile.summary, profile.roleInstruction,
                    profile.whenToUse, profile.explicitTools.orEmpty().toList(), profile.disallowedTools.toList(), profile.override)
            }
            for (server in servers) {
                addedServers += server.setting.id
                McpServerRepository.add(server.setting, server.bearer)
            }
            if (skillCandidates.isNotEmpty()) {
                when (val result = SkillRuntime.createPackageInstaller(app).installRepositoryZip(
                    { packageFile.inputStream() }, skillCandidates.map { it.relativePath })) {
                    is SkillInstallResult.Success -> addedSkills += result.installed.map { it.id }
                    is SkillInstallResult.Conflict -> error("存在已安装的同名 Skill，未覆盖原内容")
                    is SkillInstallResult.Failure -> error(result.error.message +
                        if (result.recoveryRequired) "；Skill 恢复记录已保留，请先在 Skills 页面完成恢复。" else "")
                }
            }
            skillStates.forEach { state ->
                val current = index?.listSkillsForManagement()?.firstOrNull { it.id == state.id }
                if (current?.installed == true && current.enabled != state.enabled) index?.setSkillEnabled(state.id, state.enabled)
            }
            currentCoroutineContext().ensureActive()
            // Existing data importer owns its transaction/memory rollback. Run it last,
            // preserving local Codex pools, and distinguish post-commit cleanup failures.
            if (EtaPortablePart.DATA in selected) {
                staged.file("data/legacy.json").inputStream().use {
                    EtaBackupRepository.import(app, it, onCommitted = {
                        dataCommitted = true
                        onDataCommitted()
                    }, preserveCodexAccounts = true)
                }
            }
        } catch (failure: Throwable) {
            if (dataCommitted) throw IllegalStateException("数据已导入，但后续清理未完成，请按错误提示核对当前状态。", failure)
            withContext(NonCancellable) {
                suspend fun rollback(action: suspend () -> Unit) {
                    try { action() } catch (error: Throwable) { failure.addSuppressed(error) }
                }
                for (id in addedSkills.asReversed()) rollback { check(index?.deleteSkill(id) == true) { "Skill 回滚失败" } }
                previousSkills.filter { it.installed }.forEach { entry -> rollback { index?.setSkillEnabled(entry.id, entry.enabled) } }
                for (id in addedServers.asReversed()) rollback {
                    if (McpServerRepository.serverById(id) != null) McpServerRepository.delete(id)
                }
                for (name in addedProfiles.asReversed()) rollback { SubagentProfileCatalog.deleteCustomProfile(name) }
                previousImages?.let { oldSettings -> rollback {
                    // Restore addresses before keys; a failed settings rollback must leave keys empty.
                    SettingsDataStore.setImageGenSettings(oldSettings)
                    imageCredentials.write(app, requireNotNull(previousImageCredentials))
                } }
                if (imageSettings != null) rollback { writeMetadata(app, "imagegen.json", previousImageMetadata) }
                if (preferences != null) rollback { writeMetadata(app, "preferences.json", previousPreferencesMetadata) }
                previousPreferences?.let { rollback { applyPreferences(it) } }
            }
            if (failure.suppressed.isNotEmpty()) throw IllegalStateException("恢复失败且部分回滚未完成，请保留备份并核对当前状态。", failure)
            throw failure
        }
    }

    private suspend fun currentPreferences() = EtaPortablePreferences(
        app = SettingsDataStore.settings(),
        speech = SettingsDataStore.speechSettings(),
        webTools = SettingsDataStore.webToolsSettings(),
        subagents = SettingsDataStore.subagentSettings(),
        conversationTitle = SettingsDataStore.conversationTitleSettings(),
        assistantOverlay = SettingsDataStore.assistantOverlaySettings(),
    )

    private suspend fun applyPreferences(config: EtaPortablePreferences) {
        SettingsDataStore.updateSettings { old -> config.app.copy(
            selectedProviderId = old.selectedProviderId, selectedModelId = old.selectedModelId,
        ) }
        SettingsDataStore.setSpeechSettings(config.speech)
        SettingsDataStore.setWebToolsSettings(config.webTools)
        SettingsDataStore.setSubagentSettings(config.subagents)
        config.conversationTitle?.let { SettingsDataStore.setConversationTitleSettings(it) }
        config.assistantOverlay?.let { SettingsDataStore.setAssistantOverlaySettings(it) }
    }

    private fun readPreferences(raw: String): EtaPortablePreferences {
        val payload = json.parseToJsonElement(raw).jsonObject
        val decoded = json.decodeFromString<EtaPortablePreferences>(raw)
        val legacyTitle = payload["app"]?.jsonObject?.get("autoConversationTitle")?.jsonPrimitive?.content
        return decoded.copy(
            conversationTitle = decoded.conversationTitle ?: legacyTitle?.let {
                ConversationTitleSettings(enabled = it.toBooleanStrict())
            },
            legacyApp = if ("legacyApp" in payload) decoded.legacyApp else payload["app"]?.jsonObject,
            legacySettings = if ("legacySettings" in payload) decoded.legacySettings else payload,
        )
    }

    private fun legacyPreferences(context: Context): EtaPortablePreferences? =
        readMetadata(context, "preferences.json")?.let(::readPreferences)

    internal fun portableImageSettings(settings: ImageGenSettings): ImageGenSettings {
        val independent = ImageGenSettings.STANDALONE_LINK_ID
        return settings.copy(
            enabled = false,
            gemini = settings.gemini.copy(linkedProviderId = independent),
            openAi = settings.openAi.copy(linkedProviderId = independent),
            xai = settings.xai.copy(linkedProviderId = independent),
            doubao = settings.doubao.copy(linkedProviderId = independent),
            qwen = settings.qwen.copy(linkedProviderId = independent),
            siliconFlow = settings.siliconFlow.copy(linkedProviderId = independent),
        )
    }

    /** Version 1 stored personal profiles; retain the complete payload without reviving that runtime. */
    private fun readImageSettings(raw: String): EtaPortableImageSettings {
        val payload = json.parseToJsonElement(raw).jsonObject
        if (payload["format"]?.jsonPrimitive?.content == "eta-image-settings") {
            return json.decodeFromString<EtaPortableImageSettings>(raw).also {
                require(it.version == 2) { "生图备份版本不受支持" }
            }
        }
        require("profiles" in payload || "source" in payload) { "生图备份缺少受支持的配置" }
        return EtaPortableImageSettings(legacy = payload)
    }

    private fun readLegacyImageMetadata(context: Context): JsonObject? =
        readMetadata(context, "imagegen.json")?.let { json.parseToJsonElement(it).jsonObject }

    private fun metadataFile(context: Context, name: String): AtomicFile =
        AtomicFile(File(context.filesDir, "backup-compat/$name"))

    private fun readMetadata(context: Context, name: String): String? {
        val file = metadataFile(context, name)
        return if (file.baseFile.exists()) file.openRead().use { it.readBytes().toString(Charsets.UTF_8) } else null
    }

    private fun writeMetadata(context: Context, name: String, raw: String?) {
        val file = metadataFile(context, name)
        if (raw == null) {
            file.delete()
            return
        }
        check(file.baseFile.parentFile?.let { it.isDirectory || it.mkdirs() } == true) { "无法保存备份兼容资料" }
        val stream = file.startWrite()
        try {
            stream.write(raw.toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (failure: Throwable) {
            file.failWrite(stream)
            throw failure
        }
    }

    private fun partFromPath(name: String): EtaPortablePart = when {
        name.startsWith("data/") -> EtaPortablePart.DATA
        name.startsWith("settings/") -> EtaPortablePart.SETTINGS
        name.startsWith("skills/") -> EtaPortablePart.SKILLS
        name.startsWith("subagents/") -> EtaPortablePart.SUBAGENTS
        name.startsWith("imagegen/") -> EtaPortablePart.IMAGEGEN
        name.startsWith("mcp/") -> EtaPortablePart.MCP
        else -> error("未知备份分类：$name")
    }

    private fun encryptedOutput(output: OutputStream, password: String?): OutputStream {
        if (password.isNullOrBlank()) {
            output.write(magicPlain)
            return output
        }
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        output.write(magicLocked)
        output.write(salt)
        output.write(nonce)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt), GCMParameterSpec(128, nonce))
        return CipherOutputStream(output, cipher)
    }

    private fun encryptedInput(input: InputStream, password: String?): InputStream {
        val buffered = BufferedInputStream(input)
        val marker = ByteArray(7)
        require(buffered.readNBytes(marker, 0, marker.size) == marker.size) { "备份文件不完整" }
        return when {
            marker.contentEquals(magicPlain) -> buffered
            marker.contentEquals(magicLocked) -> {
                require(!password.isNullOrBlank()) { "这是加密备份，请输入备份密码" }
                val salt = ByteArray(16)
                val nonce = ByteArray(12)
                require(buffered.readNBytes(salt, 0, salt.size) == salt.size && buffered.readNBytes(nonce, 0, nonce.size) == nonce.size) { "备份加密头不完整" }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(password, salt), GCMParameterSpec(128, nonce))
                CipherInputStream(buffered, cipher)
            }
            else -> error("不是受支持的 Eta 分类备份文件")
        }
    }

    private fun key(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, 180_000, 256)
        return try {
            SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
}
