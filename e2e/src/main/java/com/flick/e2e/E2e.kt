package com.flick.e2e

import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description
import java.io.File
import java.util.concurrent.TimeUnit

/** One phase is one `am instrument` run; the host gives each this long, then calls it hung. */
internal const val PHASE_LIMIT_MS = 175_000L

/** Any code but the runner's own (1 start, 0 ok, negatives for failures). */
private const val STATUS_CODE = 2

private const val TAG = "FlickE2e"

/** support_invitation_body in the phone app's strings.xml. */
private const val SUPPORT_INVITATION = "If Flick helped make movie night easy, you can leave a one-time tip."

/** A step that did not happen. Its message is the whole report, so it is written for a person. */
internal class StepFailure(message: String) : AssertionError(message)

/**
 * The phase rules: a hard time limit inside a watcher, so a phase that times out still leaves
 * its hierarchy and screenshot behind for the host to pull.
 */
internal fun phaseRules(): TestRule = RuleChain
    .outerRule(FailureArtifacts())
    .around(Timeout(PHASE_LIMIT_MS + 5_000L, TimeUnit.MILLISECONDS))

private class FailureArtifacts : TestWatcher() {
    override fun failed(e: Throwable?, description: Description) {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null) ?: return
        val base = "${description.testClass.simpleName}-${description.methodName}"
        runCatching { dir.mkdirs() }
        runCatching { device.dumpWindowHierarchy(File(dir, "$base.xml")) }
            .onFailure { Log.w(TAG, "hierarchy dump failed", it) }
        runCatching { device.takeScreenshot(File(dir, "$base.png")) }
            .onFailure { Log.w(TAG, "screenshot failed", it) }
    }
}

/**
 * Everything one snapshot of the accessibility tree says, across every window, so a single
 * poll reads the screen once and every question it asks gets the same answer.
 */
internal class Screen(val nodes: List<AccessibilityNodeInfo>) {
    fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? = nodes.firstOrNull(predicate)
    fun all(predicate: (AccessibilityNodeInfo) -> Boolean): List<AccessibilityNodeInfo> = nodes.filter(predicate)
    fun has(predicate: (AccessibilityNodeInfo) -> Boolean): Boolean = nodes.any(predicate)
    fun packages(): Set<String> = nodes.mapNotNull { it.packageName?.toString() }.toSet()
}

internal val AccessibilityNodeInfo.textValue: String get() = text?.toString().orEmpty()
internal val AccessibilityNodeInfo.descValue: String get() = contentDescription?.toString().orEmpty()
internal val AccessibilityNodeInfo.stateValue: String
    get() = if (Build.VERSION.SDK_INT >= 30) stateDescription?.toString().orEmpty() else ""
internal val AccessibilityNodeInfo.pkg: String get() = packageName?.toString().orEmpty()

internal val AccessibilityNodeInfo.bounds: Rect
    get() = Rect().also { getBoundsInScreen(it) }

internal fun AccessibilityNodeInfo.label(): String = listOf(textValue, descValue)
    .filter { it.isNotBlank() }.distinct().joinToString(" / ")

internal fun AccessibilityNodeInfo.hasAction(id: Int): Boolean = actionList.any { it.id == id }

/** The label a click action carries, which is how Compose's `onClick(label = …)` reaches a reader. */
internal fun AccessibilityNodeInfo.clickLabel(): String? =
    actionList.firstOrNull { it.id == AccessibilityNodeInfo.ACTION_CLICK }?.label?.toString()

/**
 * What a reader says for the node: its own label, else its descendants' text in order. Compose
 * reports a clickable's label on child nodes, not on the clickable itself.
 */
internal fun AccessibilityNodeInfo.spokenLabel(): String {
    label().takeIf { it.isNotBlank() }?.let { return it }
    val parts = mutableListOf<String>()
    fun walk(node: AccessibilityNodeInfo, depth: Int) {
        if (depth > 4) return
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            child.label().takeIf { it.isNotBlank() }?.let(parts::add)
            walk(child, depth + 1)
        }
    }
    walk(this, 0)
    return parts.joinToString(" ")
}

/** The node itself when it answers a click, else its nearest ancestor that does. */
internal fun AccessibilityNodeInfo.clickable(): AccessibilityNodeInfo? {
    var node: AccessibilityNodeInfo? = this
    repeat(8) {
        val current = node ?: return null
        if (current.isClickable || current.hasAction(AccessibilityNodeInfo.ACTION_CLICK)) return current
        node = current.parent
    }
    return null
}

/** The shared phase toolkit. One per test instance, so its budget starts with the phase. */
internal class E2e(private val appPackage: String) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val device: UiDevice = UiDevice.getInstance(instrumentation)
    private val args: Bundle = InstrumentationRegistry.getArguments()
    private val startedAt = SystemClock.elapsedRealtime()

    /** Text the failure summary must leave out, such as a pairing code's digits. */
    var redact: (String) -> Boolean = { false }

    fun arg(name: String): String = args.getString(name)?.trim()?.takeIf { it.isNotEmpty() }
        ?: throw StepFailure("The host did not pass the instrumentation argument \"$name\" (am instrument -e $name …).")

    fun optionalArg(name: String): String? = args.getString(name)?.trim()?.takeIf { it.isNotEmpty() }

    fun report(key: String, value: String) {
        instrumentation.sendStatus(STATUS_CODE, Bundle().apply { putString("flick.$key", value) })
    }

    private fun remainingMs(): Long = PHASE_LIMIT_MS - (SystemClock.elapsedRealtime() - startedAt)

    fun screen(): Screen {
        val out = ArrayList<AccessibilityNodeInfo>(512)
        val roots = runCatching { device.windowRoots }.getOrDefault(emptyList())
        roots.forEach { root -> collect(root, out, 0) }
        return Screen(out)
    }

    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (node == null || depth > 80 || out.size > 6_000) return
        out += node
        for (i in 0 until node.childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull()
            collect(child, out, depth + 1)
        }
    }

    /**
     * Polls [probe] until it answers non-null, clearing any system interruption first on
     * every pass. Never trusts `waitForIdle`: these screens animate for as long as they are up.
     * The wait is clipped to what is left of the phase, so no phase outlives its limit.
     */
    fun <T : Any> await(step: String, timeoutMs: Long, intervalMs: Long = 500L, probe: (Screen) -> T?): T =
        awaitOrNull(timeoutMs, intervalMs, probe) ?: fail(step, "it did not happen within ${timeoutMs / 1000} s")

    fun <T : Any> awaitOrNull(timeoutMs: Long, intervalMs: Long = 500L, probe: (Screen) -> T?): T? {
        val budget = minOf(timeoutMs, (remainingMs() - 4_000L).coerceAtLeast(1_000L))
        val deadline = SystemClock.elapsedRealtime() + budget
        while (true) {
            val screen = screen()
            if (clearInterruptions(screen)) {
                if (SystemClock.elapsedRealtime() >= deadline) return null
                SystemClock.sleep(intervalMs)
                continue
            }
            val answer = runCatching { probe(screen) }.getOrElse { failure ->
                if (failure is StepFailure) throw failure
                Log.w(TAG, "probe threw; retrying", failure)
                null
            }
            if (answer != null) return answer
            if (SystemClock.elapsedRealtime() >= deadline) return null
            SystemClock.sleep(intervalMs)
        }
    }

    fun pause(ms: Long) = SystemClock.sleep(ms)

    /**
     * An "isn't responding" dialog (System UI or any app) is answered with Wait, and a runtime
     * permission prompt with its allow button. True when something was pressed.
     */
    fun clearInterruptions(screen: Screen): Boolean {
        val wait = screen.find { node ->
            node.viewIdResourceName == "android:id/aerr_wait" ||
                (node.pkg == "android" && node.textValue.equals("Wait", ignoreCase = true) && node.isClickable)
        }
        if (wait != null) {
            Log.i(TAG, "answering an ANR dialog with Wait")
            tap(wait)
            return true
        }
        // The phone's one-time tip invitation, which a build with support links shows after a
        // few casts: support_invitation_body, answered with support_invitation_dismiss.
        if (screen.has { it.pkg == "com.flick.sender" && it.textValue == SUPPORT_INVITATION }) {
            val notNow = screen.find { it.pkg == "com.flick.sender" && it.textValue == "Not now" }?.clickable()
            if (notNow != null) {
                Log.i(TAG, "declining the tip invitation")
                tap(notNow)
                return true
            }
        }
        val allow = screen.find { node ->
            node.pkg.endsWith("permissioncontroller") && node.viewIdResourceName?.let { id ->
                id.endsWith(":id/permission_allow_button") ||
                    id.endsWith(":id/permission_allow_foreground_only_button") ||
                    id.endsWith(":id/permission_allow_all_button")
            } == true
        }
        if (allow != null) {
            Log.i(TAG, "allowing a runtime permission prompt")
            tap(allow)
            return true
        }
        return false
    }

    /** A real finger on the node's centre. */
    fun tap(node: AccessibilityNodeInfo) {
        val r = node.bounds
        device.click(r.centerX(), r.centerY())
    }

    /** What TalkBack's double-tap does: the node's own click action, falling back to a tap. */
    fun activate(node: AccessibilityNodeInfo) {
        val target = node.clickable() ?: node
        val done = runCatching { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
        if (!done) tap(target)
    }

    fun launch(packageName: String) {
        val context = instrumentation.context
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: fail("Launching $packageName", "the package has no launch intent; is it installed?")
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** The app's window is the one the user is looking at. */
    fun appInFront(): Boolean = runCatching {
        val automation = instrumentation.uiAutomation
        val active = automation.rootInActiveWindow?.packageName?.toString()
            ?: automation.windows.firstOrNull { it.isActive }?.root?.packageName?.toString()
        active == appPackage
    }.getOrDefault(false)

    fun summary(screen: Screen = screen()): String {
        val seen = LinkedHashSet<String>()
        screen.nodes.filter { it.isVisibleToUser }.forEach { node ->
            node.label().takeIf { it.isNotBlank() && !redact(it) }?.let { seen += it.take(90).replace('\n', ' ') }
        }
        val packages = screen.packages().joinToString(", ")
        val shown = seen.take(30).joinToString(" | ").ifEmpty { "(nothing readable)" }
        return "windows from [$packages]; visible text: $shown"
    }

    fun fail(step: String, why: String): Nothing =
        throw StepFailure("$step failed: $why. On screen: ${summary()}")
}

private val TIMECODE = Regex("""^(\d+):(\d{2})(?::(\d{2}))?$""")

/** `m:ss` or `h:mm:ss`, as Format.timecode writes them, to milliseconds. */
internal fun parseTimecode(value: String): Long? {
    val match = TIMECODE.matchEntire(value.trim()) ?: return null
    val (a, b, c) = match.destructured
    return if (c.isEmpty()) {
        (a.toLong() * 60L + b.toLong()) * 1000L
    } else {
        (a.toLong() * 3600L + b.toLong() * 60L + c.toLong()) * 1000L
    }
}
