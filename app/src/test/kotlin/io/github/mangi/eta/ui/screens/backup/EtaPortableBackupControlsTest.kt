package io.github.mangi.eta.ui.screens.backup

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.ui.app.AgentAppTheme
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class EtaPortableBackupControlsTest {
    private val categories = listOf(
        "对话·供应商·记忆·角色", "Skills 与启用状态", "自定义子代理",
        "应用设置·语音", "生图配置", "MCP 服务器与授权",
    )

    @Test
    fun sixCategoriesRemainSelectableAndEmptySelectionCannotExport() = withControls { activity, frames ->
        categories.forEach { title ->
            assertTrue("Missing category $title", texts(activity).contains(title))
            click(activity, title)
            pump(activity, frames)
        }
        assertDisabled(activity, "导出选中分类")
        click(activity, "Skills 与启用状态")
        pump(activity, frames)
        assertFalse(clickable(activity, "导出选中分类").config.contains(SemanticsProperties.Disabled))
        // Full backup remains available independently of the selected categories.
        click(activity, "创建完整加密备份")
        pump(activity, frames)
        assertTrue(texts(activity).contains("设置备份密码"))
    }

    @Test
    fun imageSettingsExportRequiresAnObfuscatedPasswordOfAtLeastEightCharacters() = withControls { activity, frames ->
        categories.filterNot { it == "生图配置" }.forEach {
            click(activity, it)
            pump(activity, frames)
        }
        click(activity, "导出选中分类")
        pump(activity, frames)
        assertTrue("Password dialog did not open: ${semanticsDump(activity)}", texts(activity).contains("设置备份密码"))
        val field = nodes(activity).singleOrNull { it.config.contains(SemanticsActions.SetText) }
            ?: error("Expected one editable password field: ${semanticsDump(activity)}")
        assertTrue(field.config.contains(SemanticsProperties.Password))
        assertEquals(true, field.config.getOrNull(SemanticsProperties.IsPasswordObfuscated))
        assertDisabled(activity, "继续")
        field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("fixture-password"))
        pump(activity, frames)
        assertFalse(clickable(activity, "继续").config.contains(SemanticsProperties.Disabled))
        // This test stops before the document picker; no export or restore is performed.
    }

    @Test
    fun anotherBackupOperationDisablesCategoryActions() = withControls(externalBusy = true) { activity, _ ->
        listOf("创建完整加密备份", "导出选中分类", "导入分类备份").forEach {
            assertDisabled(activity, it)
        }
        categories.forEach {
            assertDisabled(activity, it)
        }
    }

    private fun withControls(
        externalBusy: Boolean = false,
        block: (ComponentActivity, BroadcastFrameClock) -> Unit,
    ) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val frames = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + frames)
        val recomposer = Recomposer(scope.coroutineContext)
        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            val view = ComposeView(activity).apply {
                setParentCompositionContext(recomposer)
                setContent {
                    AgentAppTheme(appearance = AppearanceSettings(), provideGlassHost = true) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            EtaPortableBackupControls(
                                context = activity,
                                onRestoreBackup = { _, _ -> error("Unexpected restore") },
                                externalBusy = externalBusy,
                            )
                        }
                    }
                }
            }
            activity.setContentView(view)
            pump(activity, frames)
            block(activity, frames)
        } finally {
            recomposer.cancel()
            scope.cancel()
            controller.pause().stop().destroy()
        }
    }

    private fun assertDisabled(activity: ComponentActivity, title: String) {
        val matching = nodes(activity).filter { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == title }
        }
        assertTrue("Missing disabled row $title: ${semanticsDump(activity)}", matching.isNotEmpty())
        assertTrue("Disabled row still offers an action: $title", matching.none { node ->
            !node.config.contains(SemanticsProperties.Disabled) &&
                node.config.getOrNull(SemanticsActions.OnClick)?.action != null
        })
    }

    private fun semanticsDump(activity: ComponentActivity): String = nodes(activity).joinToString(" | ") {
        "id=${it.id} ${it.config}"
    }

    private fun click(activity: ComponentActivity, title: String) {
        assertEquals(true, clickable(activity, title).config[SemanticsActions.OnClick].action?.invoke())
    }

    private fun clickable(activity: ComponentActivity, title: String): SemanticsNode = nodes(activity).firstOrNull {
        it.config.contains(SemanticsActions.OnClick) &&
            it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == title }
    } ?: error("Missing clickable $title; available: ${texts(activity)}")

    private fun texts(activity: ComponentActivity): List<String> = nodes(activity).flatMap {
        it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text }
    }

    private fun pump(activity: ComponentActivity, frames: BroadcastFrameClock) {
        repeat(6) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
            frames.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
            fun force(view: View) {
                view.forceLayout()
                if (view is ViewGroup) for (i in 0 until view.childCount) force(view.getChildAt(i))
            }
            windowRoots(activity).forEach { root ->
                force(root)
                root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, 1080, 2400)
            }
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun windowRoots(activity: ComponentActivity): List<View> =
        (listOf(activity.window.decorView) + WindowInspector.getGlobalWindowViews()).distinct()

    private fun nodes(activity: ComponentActivity): List<SemanticsNode> {
        val result = mutableListOf<SemanticsNode>()
        fun visit(view: View) {
            if (view is AbstractComposeView) {
                val child = view.getChildAt(0)
                if (child != null) {
                    val owner = child.javaClass.getMethod("getSemanticsOwner").invoke(child)
                    val root = owner.javaClass.getMethod("getRootSemanticsNode").invoke(owner) as SemanticsNode
                    fun collect(node: SemanticsNode) { result += node; node.children.forEach(::collect) }
                    collect(root)
                }
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        windowRoots(activity).forEach(::visit)
        return result
    }
}
