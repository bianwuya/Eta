package io.github.mangi.eta.ui.screens.providers

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.auth.ProviderAuthException
import io.github.mangi.eta.data.repository.CodexSubscriptionUsage
import io.github.mangi.eta.data.repository.CodexSubscriptionUsageReader
import io.github.mangi.eta.data.repository.CodexSubscriptionView
import io.github.mangi.eta.data.repository.ProviderCredentialRepository
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.rememberDraftTextFieldState
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun CodexSubscriptionControls(
    providerId: String,
    loginState: ProviderLoginState,
    enabled: Boolean,
    browserError: String?,
    onOpenBrowser: () -> Unit,
    onLogin: () -> Unit,
    onRelogin: (String) -> Unit,
    onCancel: () -> Unit,
    onManageUsage: () -> Unit,
) {
    val repository = remember { ProviderCredentialRepository.codexSubscriptions() }
    val revision by repository.changes.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var accounts by remember(providerId) { mutableStateOf<List<CodexSubscriptionView>>(emptyList()) }
    var auto by remember(providerId) { mutableStateOf(true) }
    var loaded by remember(providerId) { mutableStateOf(false) }
    var error by remember(providerId) { mutableStateOf<String?>(null) }
    var managing by remember(providerId) { mutableStateOf<String?>(null) }
    var rename by remember(providerId) { mutableStateOf("") }
    var confirmExit by remember(providerId) { mutableStateOf(false) }
    var busy by remember(providerId) { mutableStateOf(false) }
    var refreshing by remember(providerId) { mutableStateOf(false) }
    var usage by remember(providerId) { mutableStateOf<Map<String, CodexSubscriptionUsage>>(emptyMap()) }
    var usageErrors by remember(providerId) { mutableStateOf<Set<String>>(emptySet()) }
    val controllers = remember(providerId) { mutableSetOf<AgentRunController>() }
    DisposableEffect(providerId) { onDispose { controllers.forEach { it.cancel() } } }

    LaunchedEffect(providerId, revision, loginState.phase) {
        try {
            val data = withContext(Dispatchers.IO) { repository.views(providerId) to repository.pool(providerId).autoSwitch }
            accounts = data.first; auto = data.second; loaded = true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = (failure as? ProviderAuthException)?.message ?: "订阅列表无法读取，请重试" }
    }

    fun operate(action: (AgentRunController) -> Unit) {
        if (busy) return
        busy = true
        val controller = AgentRunController(); controllers += controller
        scope.launch {
            try { withContext(Dispatchers.IO) { action(controller) }; error = null }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: AgentRunCancelledException) { /* Page closed. */ }
            catch (failure: Exception) { error = (failure as? ProviderAuthException)?.message ?: "操作失败，请重试" }
            finally { controller.cancel(); controllers -= controller; busy = false }
        }
    }

    fun refresh() {
        if (refreshing) return
        refreshing = true
        val targets = accounts.filter { it.loggedIn }
        val controller = AgentRunController(); controllers += controller
        scope.launch {
            try {
                val failures = mutableSetOf<String>()
                for (entry in targets) {
                    try {
                        val updated = withContext(Dispatchers.IO) { CodexSubscriptionUsageReader.refresh(providerId, entry.accountId, controller) }
                        usage = usage + (entry.accountId to updated)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (cancelled: AgentRunCancelledException) { throw cancelled }
                    catch (_: Exception) { failures += entry.accountId }
                }
                usageErrors = failures
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: AgentRunCancelledException) { /* Page closed. */ }
            finally { controller.cancel(); controllers -= controller; refreshing = false }
        }
    }
    LaunchedEffect(loaded, accounts.map { it.accountId to it.loggedIn }) {
        if (loaded && accounts.any { it.loggedIn && it.accountId !in usage }) refresh()
    }

    val allowed = enabled && !busy
    SmallTitle("Codex 订阅")
    BasicComponent(title = "${accounts.count { it.loggedIn }} 个已登录 · ${accounts.count { it.enabled }} 个已启用",
        summary = "关闭开关会保留登录，新的选择从下一请求生效。")
    SwitchPreference(title = "自动切换", summary = "额度用尽或暂时受限时，按列表顺序使用已启用的备用订阅。",
        checked = auto, enabled = allowed && loaded,
        onCheckedChange = { value -> operate { repository.autoSwitch(providerId, value) } })
    val selected = accounts.firstOrNull { it.current }
    BasicComponent(title = selected?.let { "当前使用：${it.label}" } ?: "当前没有可用订阅",
        summary = when {
            selected?.inFlight == true && !selected.enabled -> "当前请求完成后停用"
            accounts.isNotEmpty() && accounts.none { it.enabled } -> "全部订阅已停用，启用至少一个后才能继续任务。"
            auto && accounts.count { it.enabled && it.loggedIn && it.unavailableUntil == null } < 2 -> "目前没有可接替的备用订阅"
            !auto -> "自动切换已关闭"
            else -> "按下方列表顺序接替"
        })
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("订阅列表 · ${accounts.size}", modifier = Modifier.padding(top = 14.dp), color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        TextButton(text = if (refreshing) "刷新中…" else "刷新额度", enabled = !refreshing && accounts.any { it.loggedIn }, onClick = ::refresh)
    }
    if (!loaded) BasicComponent(title = if (error == null) "正在读取订阅…" else "无法读取订阅", summary = error)
    if (loaded && accounts.isEmpty()) BasicComponent(title = "还没有 Codex 订阅", summary = "添加后，可在这里逐个启用和管理。")
    accounts.forEachIndexed { index, entry ->
        key(entry.accountId) {
        CodexSubscriptionRow(entry.copy(plan = usage[entry.accountId]?.plan), index, usage[entry.accountId], entry.accountId in usageErrors, allowed,
            onEnabled = { value -> operate { repository.enable(providerId, entry.accountId, value) } },
            onPrefer = { operate { repository.prefer(providerId, entry.accountId) } },
            onManage = { rename = entry.label; confirmExit = false; managing = entry.accountId })
        }
    }
    if (usageErrors.isNotEmpty()) BasicComponent(title = "部分额度刷新失败", summary = "已保留上次额度，请点击“刷新额度”重试。")
    (browserError ?: error ?: loginState.message)?.let { BasicComponent(title = it) }
    loginState.prompt?.let { prompt ->
        BasicComponent(title = prompt.userCode ?: "等待浏览器授权", summary = "完成授权后返回 Eta")
        TextButton(text = "打开浏览器", onClick = onOpenBrowser, modifier = Modifier.padding(horizontal = 16.dp))
    }
    if (loginState.isBusy) TextButton(text = "取消", onClick = onCancel, modifier = Modifier.padding(16.dp))
    else TextButton(text = "＋ 添加订阅", enabled = allowed && loaded, onClick = onLogin,
        colors = ButtonDefaults.textButtonColorsPrimary(), modifier = Modifier.fillMaxWidth().padding(16.dp))

    val managed = accounts.firstOrNull { it.accountId == managing }
    val backdrop = currentGlassOverlayBackdrop()
    GlassDialog(show = managing != null && managed != null, backdrop = backdrop,
        title = if (confirmExit) "退出 ${managed?.label.orEmpty()}？" else "管理订阅",
        summary = if (confirmExit) "退出后会从列表移除，之后需要重新登录。" else managed?.email,
        onDismissRequest = { if (!busy) managing = null }) {
        Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
            if (confirmExit) {
                if (managed?.inFlight == true) Text("此订阅正在处理请求，请完成后再退出。")
                DialogActions(confirmText = "退出登录", destructive = true, cancelEnabled = !busy,
                    confirmEnabled = !busy && managed?.inFlight == false,
                    onCancel = { confirmExit = false }, onConfirm = {
                        managed?.let { entry -> operate { repository.remove(providerId, entry.accountId, it) } }
                        managing = null
                    })
            } else if (managed != null) {
                TextField(state = rememberDraftTextFieldState(rename) { rename = it }, label = "订阅名称",
                    lineLimits = TextFieldLineLimits.SingleLine, modifier = Modifier.fillMaxWidth())
                DialogActions(confirmText = "保存名称", confirmEnabled = !busy && rename.trim().length in 1..40,
                    onCancel = { managing = null }, onConfirm = {
                        val id = managed.accountId; val value = rename
                        operate { repository.rename(providerId, id, value) }; managing = null
                    })
                val index = accounts.indexOf(managed)
                BasicComponent(title = "切换顺序", summary = "第 ${index + 1} 位")
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(text = "上移", enabled = !busy && index > 0, onClick = { operate { repository.move(providerId, managed.accountId, -1) } }, modifier = Modifier.weight(1f))
                    TextButton(text = "下移", enabled = !busy && index < accounts.lastIndex, onClick = { operate { repository.move(providerId, managed.accountId, 1) } }, modifier = Modifier.weight(1f))
                }
                TextButton(text = "重新登录", enabled = allowed && !managed.inFlight, onClick = { onRelogin(managed.accountId); managing = null }, modifier = Modifier.fillMaxWidth())
                TextButton(text = "管理用量", enabled = allowed, onClick = { onManageUsage(); managing = null }, modifier = Modifier.fillMaxWidth())
                TextButton(text = "退出登录", enabled = !busy, onClick = { confirmExit = true }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
internal fun CodexSubscriptionRow(entry: CodexSubscriptionView, index: Int, usage: CodexSubscriptionUsage?, stale: Boolean,
    enabled: Boolean, onEnabled: (Boolean) -> Unit, onPrefer: () -> Unit, onManage: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    Column {
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.outline.copy(alpha = 0.25f)))
        SwitchPreference(title = entry.label, summary = entry.email, checked = entry.enabled, enabled = enabled, onCheckedChange = onEnabled)
        Text(when {
            entry.inFlight && !entry.enabled -> "当前请求结束后停用"
            !entry.loggedIn -> "需要重新登录"
            !entry.enabled -> "已停用 · 保留登录"
            entry.unavailableUntil != null -> if (entry.unavailableUntil == Long.MAX_VALUE) "暂不可用 · 请刷新额度" else "等待恢复 · ${timeLabel(entry.unavailableUntil)}"
            entry.current -> if (entry.inFlight) "正在使用 · 请求进行中" else "当前使用"
            else -> "已启用 · 可接替"
        }, color = if (entry.current) colors.primary else colors.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 16.dp), style = MiuixTheme.textStyles.footnote2)
        entry.plan?.let { Text(it.replaceFirstChar(Char::uppercase), modifier = Modifier.padding(horizontal = 16.dp),
            style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            val short = usage?.windows?.firstOrNull { it.seconds == 18000L } ?: usage?.windows?.firstOrNull()
            val week = usage?.windows?.firstOrNull { it.seconds == 604800L } ?: usage?.windows?.getOrNull(1)
            QuotaColumn("5 小时", short, Modifier.weight(1f))
            QuotaColumn("每周", week, Modifier.weight(1f))
        }
        if (usage != null) Text((if (stale) "刷新失败 · 上次更新 " else "更新于 ") + timeLabel(usage.updatedAt),
            modifier = Modifier.padding(horizontal = 16.dp), style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            if (index == 0) Text("首选订阅", modifier = Modifier.padding(12.dp), color = colors.primary, style = MiuixTheme.textStyles.footnote2)
            else TextButton(text = "设为首选", enabled = enabled && entry.enabled && entry.loggedIn, onClick = onPrefer)
            TextButton(text = "管理", enabled = enabled, onClick = onManage)
        }
    }
}

@Composable
private fun QuotaColumn(title: String, window: io.github.mangi.eta.data.repository.CodexQuotaWindow?, modifier: Modifier) {
    val colors = MiuixTheme.colorScheme
    Column(modifier) {
        Text(title, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
        Text(window?.remaining?.let { "剩余 ${it.toInt()}%" } ?: "未获取")
        Box(Modifier.fillMaxWidth().padding(vertical = 6.dp).height(4.dp).background(colors.outline.copy(alpha = 0.2f))) {
            window?.remaining?.let { Box(Modifier.fillMaxWidth((it / 100).toFloat()).height(4.dp).background(colors.primary)) }
        }
        Text(window?.resetAt?.let { timeLabel(it) + " 恢复" } ?: "刷新后显示恢复时间", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
    }
}

private fun timeLabel(value: Long): String = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(value))
