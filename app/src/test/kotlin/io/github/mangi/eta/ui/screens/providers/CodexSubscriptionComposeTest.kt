package io.github.mangi.eta.ui.screens.providers

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.model.AppearanceThemeMode
import io.github.mangi.eta.data.repository.CodexSubscriptionView
import io.github.mangi.eta.ui.app.AgentAppTheme
import java.io.File
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import top.yukonga.miuix.kmp.theme.MiuixTheme

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36], qualifiers = "w390dp-h844dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CodexSubscriptionComposeTest {
    @Test fun nativeRowsRenderTogetherAndSwitchDoesNotActAsAnExclusiveSelection() {
        val activityController = Robolectric.buildActivity(ComponentActivity::class.java)
        activityController.get().setTheme(android.R.style.Theme_Material_NoActionBar)
        activityController.setup().visible()
        val activity = activityController.get()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        val view = ComposeView(activity)
        view.setParentCompositionContext(recomposer)
        var dark by mutableStateOf(false)
        var accounts by mutableStateOf(listOf(
            CodexSubscriptionView("a", "主力", "main.alpha@example.com", true, true, true, false, null),
            CodexSubscriptionView("b", "备用", "backup.beta@example.com", true, true, false, false, null),
            CodexSubscriptionView("c", "日常", "daily.gamma@example.com", false, true, false, false, null),
        ))
        var manageCalls = 0
        view.setContent {
            AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT)) {
                // Robolectric bitmap canvas has no GPU RuntimeShader. Keep this test on Miuix's supported path fallback.
                CompositionLocalProvider(LocalSquircleEnabled provides false) {
                Column(Modifier.fillMaxWidth().background(MiuixTheme.colorScheme.surfaceContainer)) {
                    accounts.forEachIndexed { index, entry ->
                        CodexSubscriptionRow(entry, index, null, false, true,
                            onEnabled = { value -> accounts = accounts.map { if (it.accountId == entry.accountId) it.copy(enabled = value) else it } },
                            onPrefer = {}, onManage = { manageCalls++ })
                    }
                }
                }
            }
        }
        activity.setContentView(view)
        fun settle() {
            repeat(10) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                clock.sendFrame(SystemClock.uptimeMillis() * 1000000L)
                activity.window.decorView.forceLayout()
                val width = View.MeasureSpec.makeMeasureSpec(390, View.MeasureSpec.EXACTLY)
                val height = View.MeasureSpec.makeMeasureSpec(844, View.MeasureSpec.EXACTLY)
                activity.window.decorView.measure(width, height)
                activity.window.decorView.layout(0, 0, 390, 844)
            }
        }
        fun nodes(): List<SemanticsNode> {
            val owner = view.getChildAt(0)
            val semantics = owner.javaClass.getMethod("getSemanticsOwner").invoke(owner)
            val root = semantics.javaClass.getMethod("getUnmergedRootSemanticsNode").invoke(semantics) as SemanticsNode
            val result = mutableListOf<SemanticsNode>()
            fun visit(node: SemanticsNode) { result += node; node.children.forEach(::visit) }
            visit(root)
            return result
        }
        fun texts() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { value -> value.text } }
        try {
            settle()
            assertTrue(texts().containsAll(listOf("主力", "备用", "日常", "已停用 · 保留登录", "未获取", "首选订阅", "管理")))
            val toggles = nodes().filter { it.config.getOrNull(SemanticsProperties.ToggleableState) != null }
            assertEquals(3, toggles.size)
            val click = toggles.first().config.getOrNull(SemanticsActions.OnClick)?.action
            assertEquals(true, click?.invoke())
            settle()
            assertFalse(accounts[0].enabled)
            assertTrue(accounts[1].enabled)
            assertEquals(3, accounts.size)
            val manage = nodes().first { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "管理" } == true }
            val manageNode = nodes().firstOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null && it.boundsInRoot.contains(manage.boundsInRoot.center) }
            assertNotNull(manageNode)
            accounts = accounts.mapIndexed { index, entry -> entry.copy(enabled = index < 2) }
            for (mode in listOf(false, true)) {
                dark = mode; settle()
                val dir = System.getProperty("eta.codex.screenshotDir")?.let(::File)
                if (dir != null) {
                    check(dir.isDirectory || dir.mkdirs())
                    val bitmap = Bitmap.createBitmap(390, 844, Bitmap.Config.ARGB_8888)
                    view.draw(Canvas(bitmap))
                    File(dir, if (mode) "codex-rows-dark.png" else "codex-rows-light.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    bitmap.recycle()
                }
                assertTrue(texts().containsAll(listOf("主力", "备用", "日常")))
            }
        } finally {
            view.disposeComposition(); recomposer.cancel(); scope.cancel()
            activityController.pause().stop().destroy()
        }
    }
}
