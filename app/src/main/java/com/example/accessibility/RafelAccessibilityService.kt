package com.example.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference

/**
 * Interactive UI node indexed for hands-free "Tap by Number" screen control.
 */
data class ScreenElementNode(
    val index: Int,
    val label: String,
    val bounds: Rect,
    val isEditable: Boolean = false,
    val isClickable: Boolean = true
)

/**
 * Accessibility Service for Rafel Assistant.
 * Provides accessibility capabilities for screen navigation, hands-free Tap-by-Number indexing,
 * and on-screen text entry.
 * Note: Automated sending of messages without explicit user tap is disabled by design unless opted in.
 */
class RafelAccessibilityService : AccessibilityService() {

    enum class WhatsAppAutoSendStatus {
        SENT_VERIFIED,
        DRAFT_OPEN_NOT_SENT,
        CHAT_NOT_FOUND,
        ACCESSIBILITY_OFF
    }

    data class WhatsAppAutoSendResult(
        val status: WhatsAppAutoSendStatus,
        val detail: String
    )

    companion object {
        // Disabled: No automatic message sending or auto-clicking
        val shouldAutoClick = false
        var targetAppName = "whatsapp"
        @Volatile
        private var instanceRef: WeakReference<RafelAccessibilityService>? = null

        private val _indexedScreenElements = MutableStateFlow<List<ScreenElementNode>>(emptyList())
        val indexedScreenElementsFlow: StateFlow<List<ScreenElementNode>> = _indexedScreenElements.asStateFlow()

        private val _isNumberOverlayVisible = MutableStateFlow(false)
        val isNumberOverlayVisibleFlow: StateFlow<Boolean> = _isNumberOverlayVisible.asStateFlow()

        @Volatile
        private var lastAutoScanTimestampMs: Long = 0L

        val instance: RafelAccessibilityService?
            get() = instanceRef?.get()

        /**
         * Pure deterministic sorter and deduplicator for Tap-by-Number badges.
         * Orders visible interactive nodes top-to-bottom (in 48px row bands), then left-to-right,
         * removes overlapping duplicate containers, and assigns 1-based badge numbers.
         */
        fun sortAndIndexCandidates(
            candidates: List<ScreenElementNode>,
            maxCount: Int = 45
        ): List<ScreenElementNode> {
            val valid = candidates.filter { el ->
                val b = el.bounds
                !b.isEmpty && b.width() >= 12 && b.height() >= 12 && b.right > 0 && b.bottom > 0
            }
            val sorted = valid.sortedWith(
                compareBy<ScreenElementNode>({ it.bounds.top / 48 }, { it.bounds.left }, { it.bounds.top })
            )
            val deduped = mutableListOf<ScreenElementNode>()
            for (el in sorted) {
                val cx = el.bounds.centerX()
                val cy = el.bounds.centerY()
                val duplicate = deduped.any { existing ->
                    kotlin.math.abs(existing.bounds.centerX() - cx) <= 24 &&
                        kotlin.math.abs(existing.bounds.centerY() - cy) <= 24
                }
                if (!duplicate) {
                    deduped.add(el)
                    if (deduped.size >= maxCount) break
                }
            }
            return deduped.mapIndexed { idx, node ->
                node.copy(index = idx + 1)
            }
        }

        fun scanInteractiveElements(): List<ScreenElementNode> {
            val inst = instance ?: return emptyList()
            val root = inst.rootInActiveWindow ?: return emptyList()
            val rawCandidates = mutableListOf<ScreenElementNode>()
            collectInteractiveNodes(root, rawCandidates, depth = 0)
            val indexed = sortAndIndexCandidates(rawCandidates)
            _indexedScreenElements.value = indexed
            return indexed
        }

        private fun collectInteractiveNodes(
            node: AccessibilityNodeInfo?,
            out: MutableList<ScreenElementNode>,
            depth: Int
        ) {
            if (node == null || depth > 28 || out.size >= 160) return
            if (node.isPassword || !node.isVisibleToUser) return

            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val isInteractive = node.isClickable || node.isEditable || node.isCheckable
            if (isInteractive && !bounds.isEmpty && bounds.width() >= 16 && bounds.height() >= 16) {
                val label = resolveElementLabel(node)
                out.add(
                    ScreenElementNode(
                        index = 0,
                        label = label,
                        bounds = bounds,
                        isEditable = node.isEditable,
                        isClickable = node.isClickable || node.isCheckable
                    )
                )
            }

            val count = node.childCount
            for (i in 0 until count) {
                collectInteractiveNodes(node.getChild(i), out, depth + 1)
            }
        }

        private fun resolveElementLabel(node: AccessibilityNodeInfo): String {
            val directText = node.text?.toString()?.trim().orEmpty()
            if (directText.isNotBlank()) return directText.take(40)
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if (desc.isNotBlank()) return desc.take(40)
            val childLabels = mutableListOf<String>()
            for (i in 0 until node.childCount.coerceAtMost(6)) {
                val child = node.getChild(i) ?: continue
                if (child.isPassword) continue
                val t = child.text?.toString()?.trim().orEmpty()
                val d = child.contentDescription?.toString()?.trim().orEmpty()
                if (t.isNotBlank()) childLabels.add(t)
                else if (d.isNotBlank()) childLabels.add(d)
            }
            if (childLabels.isNotEmpty()) return childLabels.joinToString(" ").take(40)
            return if (node.isEditable) "Text field" else "Item"
        }

        fun showScreenNumbers(): String {
            if (instance == null) {
                return "ACCESSIBILITY_OFF: Accessibility Service OFF hai. Screen numbers dikhane ke liye Android Settings mein 'Rafel Automation' ON karein."
            }
            val elements = scanInteractiveElements()
            if (elements.isEmpty()) {
                _isNumberOverlayVisible.value = false
                return "EMPTY: Is screen par koi clickable item number karne ke liye nahi mila."
            }
            _isNumberOverlayVisible.value = true
            runCatching { com.example.RafelForegroundService.showFloating() }
            val preview = elements.take(6).joinToString(", ") { "#${it.index} ${it.label}" }
            return "SUCCESS: Screen par ${elements.size} clickable items ko 1 se ${elements.size} tak number kar diya hai ($preview). Kisi bhi number par tap karne ke liye bolein 'number X dabao'."
        }

        fun hideScreenNumbers(): String {
            _isNumberOverlayVisible.value = false
            _indexedScreenElements.value = emptyList()
            return "SUCCESS: Screen numbers overlay hata diya gaya hai."
        }

        fun tapElementByNumber(number: Int, textToType: String? = null): String {
            val inst = instance
                ?: return "ACCESSIBILITY_OFF: Accessibility Service OFF hai. Number tap karne ke liye 'Rafel Automation' ON karein."
            if (number <= 0) {
                return "ERROR: Valid screen number batayein (1 ya usse bada)."
            }
            val currentList = _indexedScreenElements.value.ifEmpty { scanInteractiveElements() }
            if (currentList.isEmpty()) {
                return "FAILED: Screen par koi clickable items nahi mile. Pehle 'numbers dikhao' bolein."
            }
            val target = currentList.firstOrNull { it.index == number }
                ?: return "FAILED: Screen par number #$number nahi mila (कुल ${currentList.size} items available hain)."

            val clicked = dispatchGestureClick(target.bounds.centerX().toFloat(), target.bounds.centerY().toFloat())
            if (!clicked) {
                return "FAILED: Number #$number (${target.label}) par tap gesture dispatch nahi ho paya."
            }

            if (!textToType.isNullOrBlank()) {
                val root = inst.rootInActiveWindow
                val editableAtBounds = findEditableNodeAtBounds(root, target.bounds, 0)
                    ?: root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?: findFirstEditableNode(root, 0)
                if (editableAtBounds != null) {
                    val args = android.os.Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToType)
                    }
                    if (editableAtBounds.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                        return "SUCCESS: Number #$number (${target.label}) mein \"$textToType\" type kar diya."
                    }
                }
                return "PARTIAL_SUCCESS: Number #$number (${target.label}) par tap kar diya, lekin text field focus/type verify nahi hua."
            }

            // Refresh or hide badges cleanly after tapping
            if (_isNumberOverlayVisible.value) {
                Handler(Looper.getMainLooper()).postDelayed({
                    if (_isNumberOverlayVisible.value) {
                        scanInteractiveElements()
                    }
                }, 450L)
            }
            return "SUCCESS: Number #$number (${target.label}) par tap kar diya."
        }

        fun typeTextOnScreenWithField(text: String, fieldNumber: Int? = null): String {
            if (instance == null) {
                return "ACCESSIBILITY_OFF: Accessibility Service OFF hai. Screen par type karne ke liye 'Rafel Automation' ON karein."
            }
            val cleanText = text.trim()
            if (cleanText.isBlank()) {
                return "ERROR: Type karne ke liye text khaali hai."
            }
            if (fieldNumber != null && fieldNumber > 0) {
                return tapElementByNumber(fieldNumber, textToType = cleanText)
            }
            val typed = typeTextOnScreen(cleanText)
            return if (typed) {
                "SUCCESS: Active input field mein \"$cleanText\" type kar diya."
            } else {
                "FAILED: Screen par koi active editable text box nahi mila. Pehle kisi input box par tap karein ya 'numbers dikhao' bolein."
            }
        }

        private fun findEditableNodeAtBounds(
            node: AccessibilityNodeInfo?,
            targetBounds: Rect,
            depth: Int
        ): AccessibilityNodeInfo? {
            if (node == null || depth > 25) return null
            if (node.isEditable && node.isVisibleToUser && !node.isPassword) {
                val b = Rect()
                node.getBoundsInScreen(b)
                if (Rect.intersects(b, targetBounds)) return node
            }
            for (i in 0 until node.childCount) {
                val found = findEditableNodeAtBounds(node.getChild(i), targetBounds, depth + 1)
                if (found != null) return found
            }
            return null
        }

        internal fun setIndexedElementsForTesting(elements: List<ScreenElementNode>, visible: Boolean) {
            _indexedScreenElements.value = elements
            _isNumberOverlayVisible.value = visible
        }

        fun dispatchGestureClick(x: Float, y: Float): Boolean {
            val inst = instance ?: return false
            val path = Path()
            path.moveTo(x, y)
            path.lineTo(x, y)

            val builder = GestureDescription.Builder()
            builder.addStroke(GestureDescription.StrokeDescription(path, 0, 50))
            val gesture = builder.build()

            return inst.dispatchGesture(gesture, null, null)
        }

        fun clickTextOnScreen(text: String): Boolean {
            val inst = instance ?: return false
            val root = inst.rootInActiveWindow ?: return false
            val nodes = root.findAccessibilityNodeInfosByText(text)
            for (node in nodes) {
                var current: AccessibilityNodeInfo? = node
                while (current != null) {
                    val bounds = Rect()
                    current.getBoundsInScreen(bounds)
                    if (!bounds.isEmpty && (current.isClickable || current == node)) {
                        val x = bounds.centerX().toFloat()
                        val y = bounds.centerY().toFloat()
                        if (dispatchGestureClick(x, y)) return true
                    }
                    current = current.parent
                }
            }
            return false
        }

        fun hasTextOnScreen(text: String): Boolean {
            val inst = instance ?: return false
            val root = inst.rootInActiveWindow ?: return false
            val matches = root.findAccessibilityNodeInfosByText(text)
            if (matches.any { it.isVisibleToUser }) return true
            val visibleDump = extractTextFromNode(root)
            return visibleDump.contains(text, ignoreCase = true)
        }

        suspend fun waitForTextOnScreen(text: String, timeoutMs: Long = 3000L): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(300L, 15000L)
            while (System.currentTimeMillis() <= deadline) {
                if (hasTextOnScreen(text)) return true
                kotlinx.coroutines.delay(250L)
            }
            return false
        }

        fun typeTextOnScreen(text: String): Boolean {
            val inst = instance ?: return false
            val root = inst.rootInActiveWindow ?: return false
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFirstEditableNode(root, 0)
                ?: return false
            val args = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }

        private fun findFirstEditableNode(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 25) return null
            if (node.isEditable && node.isVisibleToUser && !node.isPassword) return node
            for (i in 0 until node.childCount) {
                val found = findFirstEditableNode(node.getChild(i), depth + 1)
                if (found != null) return found
            }
            return null
        }

        /**
         * Reads visible text from the active window without MediaProjection,
         * explicitly excluding password fields (`isPassword == true`).
         */
        fun readVisibleScreenText(): String {
            val inst = instance
                ?: return "ACCESSIBILITY_OFF: Accessibility Service is OFF. Turn ON 'Rafel Automation' in Android Accessibility Settings to read screen text."
            val root = inst.rootInActiveWindow
                ?: return "EMPTY: Active window content is currently unavailable."
            val extracted = extractTextFromNode(root)
            return if (extracted.isBlank()) {
                "EMPTY: No readable text found on the current screen."
            } else {
                "SCREEN_TEXT:\n$extracted"
            }
        }

        fun extractTextFromNode(root: AccessibilityNodeInfo?): String {
            if (root == null) return ""
            val lines = mutableListOf<String>()
            val seen = HashSet<String>()
            collectNodeText(root, lines, seen, depth = 0, maxChars = 3500, currentChars = intArrayOf(0))
            return lines.joinToString("\n")
        }

        private fun collectNodeText(
            node: AccessibilityNodeInfo?,
            out: MutableList<String>,
            seen: HashSet<String>,
            depth: Int,
            maxChars: Int,
            currentChars: IntArray
        ) {
            if (node == null || depth > 30 || currentChars[0] >= maxChars) return
            if (node.isPassword) return
            if (!node.isVisibleToUser) {
                // Still inspect children only if container itself isn't hiding everything; wait—skip invisible branches cleanly
                return
            }

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            for (candidate in listOf(text, desc)) {
                if (candidate.isNotBlank() && seen.add(candidate)) {
                    out.add(candidate)
                    currentChars[0] += candidate.length + 1
                    if (currentChars[0] >= maxChars) return
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                if (currentChars[0] >= maxChars) break
                val child = node.getChild(i)
                collectNodeText(child, out, seen, depth + 1, maxChars, currentChars)
            }
        }

        fun performNavigationOrScroll(action: String): String {
            val inst = instance
                ?: return "ACCESSIBILITY_OFF: Accessibility Service is OFF. Turn ON 'Rafel Automation' in Android Accessibility Settings."

            return when (action.lowercase().trim()) {
                "back" -> {
                    if (inst.performGlobalAction(GLOBAL_ACTION_BACK)) "SUCCESS: Navigated back."
                    else "ERROR: Failed to navigate back."
                }
                "home" -> {
                    if (inst.performGlobalAction(GLOBAL_ACTION_HOME)) "SUCCESS: Navigated to home screen."
                    else "ERROR: Failed to navigate home."
                }
                "recents" -> {
                    if (inst.performGlobalAction(GLOBAL_ACTION_RECENTS)) "SUCCESS: Opened recent apps."
                    else "ERROR: Failed to open recent apps."
                }
                "notifications" -> {
                    if (inst.performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)) "SUCCESS: Opened notification panel."
                    else "ERROR: Failed to open notification panel."
                }
                "quick_settings" -> {
                    if (inst.performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)) "SUCCESS: Opened quick settings."
                    else "ERROR: Failed to open quick settings."
                }
                "scroll_down", "down" -> performScroll(inst, forward = true)
                "scroll_up", "up" -> performScroll(inst, forward = false)
                "scroll_left", "swipe_left" -> performHorizontalSwipe(inst, swipeLeft = true)
                "scroll_right", "swipe_right" -> performHorizontalSwipe(inst, swipeLeft = false)
                else -> "ERROR: Unknown accessibility gesture '$action'."
            }
        }

        private fun performHorizontalSwipe(inst: AccessibilityService, swipeLeft: Boolean): String {
            val metrics = inst.resources.displayMetrics
            val cy = metrics.heightPixels * 0.5f
            val startX = if (swipeLeft) metrics.widthPixels * 0.80f else metrics.widthPixels * 0.20f
            val endX = if (swipeLeft) metrics.widthPixels * 0.20f else metrics.widthPixels * 0.80f
            val path = Path().apply {
                moveTo(startX, cy)
                lineTo(endX, cy)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 240))
                .build()
            return if (inst.dispatchGesture(gesture, null, null)) {
                if (swipeLeft) "SUCCESS: Swiped left." else "SUCCESS: Swiped right."
            } else {
                "ERROR: Unable to swipe current screen."
            }
        }

        private fun performScroll(inst: AccessibilityService, forward: Boolean): String {
            val root = inst.rootInActiveWindow
            val nodeAction = if (forward) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            } else {
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }

            if (root != null) {
                val scrollable = findScrollableNode(root, depth = 0)
                if (scrollable != null && scrollable.performAction(nodeAction)) {
                    return if (forward) "SUCCESS: Scrolled down." else "SUCCESS: Scrolled up."
                }
                if (root.performAction(nodeAction)) {
                    return if (forward) "SUCCESS: Scrolled down." else "SUCCESS: Scrolled up."
                }
            }

            // Gesture swipe fallback for Compose/custom lists
            val metrics = inst.resources.displayMetrics
            val cx = metrics.widthPixels / 2f
            val startY = if (forward) metrics.heightPixels * 0.72f else metrics.heightPixels * 0.30f
            val endY = if (forward) metrics.heightPixels * 0.28f else metrics.heightPixels * 0.74f
            val path = Path().apply {
                moveTo(cx, startY)
                lineTo(cx, endY)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 260))
                .build()
            return if (inst.dispatchGesture(gesture, null, null)) {
                if (forward) "SUCCESS: Scrolled down." else "SUCCESS: Scrolled up."
            } else {
                "ERROR: Unable to scroll current screen."
            }
        }

        private fun findScrollableNode(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 25) return null
            if (node.isScrollable && node.isVisibleToUser) return node
            for (i in 0 until node.childCount) {
                val found = findScrollableNode(node.getChild(i), depth + 1)
                if (found != null) return found
            }
            return null
        }

        private val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
        private val WHATSAPP_PLACEHOLDER_HINTS = setOf(
            "message", "type a message", "send a message", "संदेश", "मैसेज", "मैसेज लिखें"
        )

        fun isWhatsAppPackage(packageName: CharSequence?): Boolean {
            val pkg = packageName?.toString()?.trim()?.lowercase() ?: return false
            return pkg in WHATSAPP_PACKAGES
        }

        /**
         * Finds the WhatsApp message input box (`:id/entry`) from the given Accessibility tree.
         */
        fun findWhatsAppEntryNode(
            root: AccessibilityNodeInfo?,
            targetPackage: String? = null
        ): AccessibilityNodeInfo? {
            if (root == null) return null
            val candidateIds = buildList {
                if (!targetPackage.isNullOrBlank()) add("$targetPackage:id/entry")
                add("com.whatsapp:id/entry")
                add("com.whatsapp.w4b:id/entry")
            }.distinct()

            for (resId in candidateIds) {
                val found = runCatching { root.findAccessibilityNodeInfosByViewId(resId) }.getOrNull().orEmpty()
                val visible = found.firstOrNull { it.isVisibleToUser } ?: found.firstOrNull()
                if (visible != null) return visible
            }
            return findNodeByResourceSuffix(root, ":id/entry", depth = 0)
                ?: findFirstEditableNode(root, depth = 0)
        }

        /**
         * Finds the WhatsApp Send button prioritizing resource IDs `com.whatsapp:id/send` and
         * `com.whatsapp.w4b:id/send`, falling back to text/contentDescription "Send" / "भेजें".
         */
        fun findWhatsAppSendButtonNode(
            root: AccessibilityNodeInfo?,
            targetPackage: String? = null
        ): AccessibilityNodeInfo? {
            if (root == null) return null
            val candidateIds = buildList {
                if (!targetPackage.isNullOrBlank()) add("$targetPackage:id/send")
                add("com.whatsapp:id/send")
                add("com.whatsapp.w4b:id/send")
            }.distinct()

            for (resId in candidateIds) {
                val found = runCatching { root.findAccessibilityNodeInfosByViewId(resId) }.getOrNull().orEmpty()
                for (node in found) {
                    val clickable = findClickableSelfOrParent(node)
                    if (clickable != null) return clickable
                }
            }

            findNodeByResourceSuffix(root, ":id/send", depth = 0)?.let { node ->
                findClickableSelfOrParent(node)?.let { return it }
            }

            // Fallback: Match visible "Send" or "भेजें" by text or contentDescription
            val labels = listOf("Send", "भेजें")
            for (label in labels) {
                val byText = runCatching { root.findAccessibilityNodeInfosByText(label) }.getOrNull().orEmpty()
                for (node in byText) {
                    val desc = node.contentDescription?.toString()?.trim().orEmpty()
                    val txt = node.text?.toString()?.trim().orEmpty()
                    if (desc.equals(label, ignoreCase = true) || txt.equals(label, ignoreCase = true)) {
                        findClickableSelfOrParent(node)?.let { return it }
                    }
                }
            }
            return findNodeByExactLabelOrDesc(root, labels, depth = 0)
        }

        /**
         * Verifies whether the WhatsApp `:id/entry` field actually contains the expected draft message
         * (and is not merely empty or displaying a placeholder hint).
         */
        fun hasDraftInEntryNode(entryNode: AccessibilityNodeInfo?, expectedDraft: String): Boolean {
            if (entryNode == null) return false
            val expectedClean = expectedDraft.trim()
            if (expectedClean.isBlank()) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && entryNode.isShowingHintText) return false

            val currentText = entryNode.text?.toString()?.trim().orEmpty()
            if (currentText.isBlank()) return false
            if (currentText.lowercase() in WHATSAPP_PLACEHOLDER_HINTS &&
                !expectedClean.equals(currentText, ignoreCase = true)
            ) {
                return false
            }

            if (currentText.contains(expectedClean, ignoreCase = true)) return true
            val snippet = expectedClean.take(18)
            return snippet.isNotBlank() && currentText.contains(snippet, ignoreCase = true)
        }

        /**
         * Verifies that the WhatsApp `:id/entry` field cleared after clicking Send.
         */
        fun isEntryNodeCleared(entryNode: AccessibilityNodeInfo?, sentDraft: String): Boolean {
            if (entryNode == null) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && entryNode.isShowingHintText) return true
            val currentText = entryNode.text?.toString()?.trim().orEmpty()
            if (currentText.isBlank()) return true
            if (currentText.lowercase() in WHATSAPP_PLACEHOLDER_HINTS) return true
            return !hasDraftInEntryNode(entryNode, sentDraft)
        }

        /**
         * Opt-in WhatsApp auto-send helper.
         * Waits up to [timeoutMs] (~3s) for WhatsApp chat screen, verifies draft text inside `:id/entry`,
         * clicks `:id/send` (or "Send"/"भेजें"), and verifies `:id/entry` cleared before returning SENT_VERIFIED.
         */
        suspend fun autoSendWhatsAppDraft(
            targetPackage: String,
            expectedDraft: String,
            timeoutMs: Long = 4500L
        ): WhatsAppAutoSendResult {
            val inst = instance ?: return WhatsAppAutoSendResult(
                status = WhatsAppAutoSendStatus.ACCESSIBILITY_OFF,
                detail = "Accessibility Service is OFF."
            )
            if (expectedDraft.isBlank()) {
                return WhatsAppAutoSendResult(
                    status = WhatsAppAutoSendStatus.DRAFT_OPEN_NOT_SENT,
                    detail = "No draft message provided to auto-send."
                )
            }

            val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(1000L, 6000L)
            while (System.currentTimeMillis() <= deadline) {
                val root = inst.rootInActiveWindow
                if (root != null && isWhatsAppPackage(root.packageName)) {
                    val entryNode = findWhatsAppEntryNode(root, targetPackage)
                    if (hasDraftInEntryNode(entryNode, expectedDraft)) {
                        val sendButton = findWhatsAppSendButtonNode(root, targetPackage)
                        if (sendButton != null && clickNodeOrBoundsGesture(inst, sendButton)) {
                            // Verify message box cleared before reporting success
                            repeat(6) {
                                kotlinx.coroutines.delay(180L)
                                val postRoot = inst.rootInActiveWindow
                                val postEntry = findWhatsAppEntryNode(postRoot, targetPackage)
                                if (isEntryNodeCleared(postEntry, expectedDraft)) {
                                    return WhatsAppAutoSendResult(
                                        status = WhatsAppAutoSendStatus.SENT_VERIFIED,
                                        detail = "Verified draft cleared after Send click."
                                    )
                                }
                            }
                            return WhatsAppAutoSendResult(
                                status = WhatsAppAutoSendStatus.DRAFT_OPEN_NOT_SENT,
                                detail = "Send button tapped, but draft clearance could not be verified."
                            )
                        }
                    }
                }
                kotlinx.coroutines.delay(220L)
            }

            return WhatsAppAutoSendResult(
                status = WhatsAppAutoSendStatus.DRAFT_OPEN_NOT_SENT,
                detail = "WhatsApp chat draft timed out before auto-send could verify."
            )
        }

        /**
         * Accessibility in-app WhatsApp search fallback when Contacts lookup fails or READ_CONTACTS is unavailable:
         * Waits for WhatsApp, taps Search, types [contactName], opens the matching chat, types [message]
         * into `:id/entry`, and either auto-sends (if [autoSend] is true) or leaves draft ready truthfully.
         */
        suspend fun sendOrDraftViaWhatsAppSearch(
            targetPackage: String,
            contactName: String,
            message: String,
            autoSend: Boolean
        ): WhatsAppAutoSendResult {
            val inst = instance ?: return WhatsAppAutoSendResult(
                status = WhatsAppAutoSendStatus.ACCESSIBILITY_OFF,
                detail = "Accessibility Service is OFF."
            )

            // 1. Wait for WhatsApp main screen
            val openDeadline = System.currentTimeMillis() + 3000L
            var waRoot: AccessibilityNodeInfo? = null
            while (System.currentTimeMillis() <= openDeadline) {
                val r = inst.rootInActiveWindow
                if (r != null && isWhatsAppPackage(r.packageName)) {
                    waRoot = r
                    break
                }
                kotlinx.coroutines.delay(220L)
            }
            if (waRoot == null) {
                return WhatsAppAutoSendResult(
                    status = WhatsAppAutoSendStatus.CHAT_NOT_FOUND,
                    detail = "WhatsApp window did not become active."
                )
            }

            // 2. Tap Search button/bar (if inside an old chat without search icon, press Back once and retry)
            var searchNode = findWhatsAppSearchNode(waRoot, targetPackage)
            if (searchNode == null) {
                inst.performGlobalAction(GLOBAL_ACTION_BACK)
                kotlinx.coroutines.delay(500L)
                val backRoot = inst.rootInActiveWindow
                if (backRoot != null && isWhatsAppPackage(backRoot.packageName)) {
                    waRoot = backRoot
                    searchNode = findWhatsAppSearchNode(waRoot, targetPackage)
                }
            }
            if (searchNode != null) {
                clickNodeOrBoundsGesture(inst, searchNode)
                kotlinx.coroutines.delay(450L)
            }

            // 3. Type contactName into search input
            val searchRoot = inst.rootInActiveWindow
            val searchInput = findNodeByResourceSuffix(searchRoot, ":id/search_src_text", 0)
                ?: findNodeByResourceSuffix(searchRoot, ":id/search_input", 0)
                ?: findFirstEditableNode(searchRoot, 0)
            if (searchInput == null) {
                return WhatsAppAutoSendResult(
                    status = WhatsAppAutoSendStatus.CHAT_NOT_FOUND,
                    detail = "Could not locate WhatsApp search input."
                )
            }
            if (!searchInput.isFocused) {
                searchInput.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                searchInput.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                kotlinx.coroutines.delay(120L)
            }
            val searchArgs = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, contactName)
            }
            searchInput.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, searchArgs)

            // 4. Poll up to 2000ms for matching chat row and open it
            val resultsDeadline = System.currentTimeMillis() + 2000L
            var clickedChat = false
            while (System.currentTimeMillis() <= resultsDeadline) {
                kotlinx.coroutines.delay(250L)
                val resultsRoot = inst.rootInActiveWindow
                if (clickMatchingWhatsAppChatResult(inst, resultsRoot, contactName)) {
                    clickedChat = true
                    break
                }
            }
            if (!clickedChat) {
                return WhatsAppAutoSendResult(
                    status = WhatsAppAutoSendStatus.CHAT_NOT_FOUND,
                    detail = "No WhatsApp chat matched '$contactName'."
                )
            }

            // 5. Wait for `:id/entry` in the opened chat
            val chatDeadline = System.currentTimeMillis() + 2500L
            var entryNode: AccessibilityNodeInfo? = null
            while (System.currentTimeMillis() <= chatDeadline) {
                val chatRoot = inst.rootInActiveWindow
                if (chatRoot != null && isWhatsAppPackage(chatRoot.packageName)) {
                    entryNode = findWhatsAppEntryNode(chatRoot, targetPackage)
                    if (entryNode != null) break
                }
                kotlinx.coroutines.delay(200L)
            }

            if (entryNode == null) {
                return WhatsAppAutoSendResult(
                    status = WhatsAppAutoSendStatus.CHAT_NOT_FOUND,
                    detail = "Chat input field did not appear for '$contactName'."
                )
            }

            // 6. Type message draft into `:id/entry`
            if (message.isNotBlank()) {
                if (!entryNode.isFocused) {
                    entryNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    entryNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    kotlinx.coroutines.delay(120L)
                }
                val msgArgs = android.os.Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, message)
                }
                entryNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, msgArgs)
                kotlinx.coroutines.delay(350L)
            }

            // 7. Auto-send if enabled and verified; otherwise leave draft truthfully
            return if (autoSend && message.isNotBlank()) {
                autoSendWhatsAppDraft(targetPackage, message, timeoutMs = 4500L)
            } else {
                WhatsAppAutoSendResult(
                    status = WhatsAppAutoSendStatus.DRAFT_OPEN_NOT_SENT,
                    detail = "WhatsApp chat opened via search with message draft ready."
                )
            }
        }

        private fun clickNodeOrBoundsGesture(
            inst: AccessibilityService,
            node: AccessibilityNodeInfo?
        ): Boolean {
            if (node == null) return false
            val clickable = findClickableSelfOrParent(node)
            if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            val bounds = Rect()
            (clickable ?: node).getBoundsInScreen(bounds)
            if (bounds.isEmpty && clickable != null) {
                node.getBoundsInScreen(bounds)
            }
            if (!bounds.isEmpty) {
                val path = Path().apply {
                    moveTo(bounds.centerX().toFloat(), bounds.centerY().toFloat())
                    lineTo(bounds.centerX().toFloat(), bounds.centerY().toFloat())
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
                    .build()
                return inst.dispatchGesture(gesture, null, null)
            }
            return false
        }

        private fun findWhatsAppSearchNode(
            root: AccessibilityNodeInfo?,
            targetPackage: String
        ): AccessibilityNodeInfo? {
            if (root == null) return null
            val searchIds = listOf(
                "$targetPackage:id/menuitem_search",
                "$targetPackage:id/my_search_bar",
                "$targetPackage:id/search_bar_inner",
                "com.whatsapp:id/menuitem_search",
                "com.whatsapp.w4b:id/menuitem_search"
            )
            for (id in searchIds) {
                val nodes = runCatching { root.findAccessibilityNodeInfosByViewId(id) }.getOrNull().orEmpty()
                for (node in nodes) {
                    findClickableSelfOrParent(node)?.let { return it }
                }
            }
            return findNodeByExactLabelOrDesc(root, listOf("Search", "Ask Meta AI or Search", "खोजें"), 0)
        }

        private fun clickMatchingWhatsAppChatResult(
            inst: AccessibilityService,
            root: AccessibilityNodeInfo?,
            contactName: String
        ): Boolean {
            if (root == null) return false
            val matches = runCatching { root.findAccessibilityNodeInfosByText(contactName) }.getOrNull().orEmpty()
            for (node in matches) {
                // Avoid clicking the search EditText itself
                if (node.isEditable) continue
                if (clickNodeOrBoundsGesture(inst, node)) {
                    return true
                }
            }

            // Phonetic / cross-script fallback across visible row labels
            val targetPhonetic = com.example.phone.PhoneControlManager.phoneticContactKey(contactName)
            val targetLower = contactName.trim().lowercase()
            if (targetPhonetic.isNotBlank() || targetLower.isNotBlank()) {
                val phoneticNode = findPhoneticChatRowNode(root, targetLower, targetPhonetic, depth = 0)
                if (phoneticNode != null && clickNodeOrBoundsGesture(inst, phoneticNode)) {
                    return true
                }
            }
            return false
        }

        private fun findPhoneticChatRowNode(
            node: AccessibilityNodeInfo?,
            targetLower: String,
            targetPhonetic: String,
            depth: Int
        ): AccessibilityNodeInfo? {
            if (node == null || depth > 25) return null
            if (!node.isEditable && node.isVisibleToUser && !node.isPassword) {
                val txt = node.text?.toString()?.trim().orEmpty()
                if (txt.isNotBlank()) {
                    val lowerTxt = txt.lowercase()
                    val rowPhonetic = com.example.phone.PhoneControlManager.phoneticContactKey(txt)
                    if ((targetLower.isNotBlank() && lowerTxt.contains(targetLower)) ||
                        (targetPhonetic.isNotBlank() && rowPhonetic.isNotBlank() &&
                            (rowPhonetic == targetPhonetic || rowPhonetic.contains(targetPhonetic) || targetPhonetic.contains(rowPhonetic)))
                    ) {
                        return node
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val found = findPhoneticChatRowNode(node.getChild(i), targetLower, targetPhonetic, depth + 1)
                if (found != null) return found
            }
            return null
        }

        private fun findNodeByResourceSuffix(
            node: AccessibilityNodeInfo?,
            suffix: String,
            depth: Int
        ): AccessibilityNodeInfo? {
            if (node == null || depth > 25) return null
            val resName = node.viewIdResourceName
            if (!resName.isNullOrBlank() && resName.endsWith(suffix)) {
                return node
            }
            for (i in 0 until node.childCount) {
                val found = findNodeByResourceSuffix(node.getChild(i), suffix, depth + 1)
                if (found != null) return found
            }
            return null
        }

        private fun findNodeByExactLabelOrDesc(
            node: AccessibilityNodeInfo?,
            labels: List<String>,
            depth: Int
        ): AccessibilityNodeInfo? {
            if (node == null || depth > 25) return null
            val txt = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if (labels.any { it.equals(txt, ignoreCase = true) || it.equals(desc, ignoreCase = true) }) {
                findClickableSelfOrParent(node)?.let { return it }
            }
            for (i in 0 until node.childCount) {
                val found = findNodeByExactLabelOrDesc(node.getChild(i), labels, depth + 1)
                if (found != null) return found
            }
            return null
        }

        private fun findClickableSelfOrParent(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            var current = node
            var hops = 0
            while (current != null && hops < 6) {
                if (current.isClickable) return current
                current = current.parent
                hops++
            }
            return null
        }

        /**
         * Optional Send button tap ONLY when explicitly confirmed by the user (`confirmed == true`).
         */
        fun tapSendButtonIfConfirmed(confirmed: Boolean): String {
            if (!confirmed) {
                return "DENIED: Send button tap requires explicit user confirmation."
            }
            val inst = instance
                ?: return "ACCESSIBILITY_OFF: Accessibility Service is OFF."
            val root = inst.rootInActiveWindow
                ?: return "EMPTY: Active screen unavailable."
            val sendBtn = findWhatsAppSendButtonNode(root, root.packageName?.toString())
            if (sendBtn != null && sendBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return "SUCCESS: Tapped Send button as explicitly confirmed."
            }
            return "NOT_FOUND: Could not find a clickable Send button on screen."
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        Log.d("RafelAccessibility", "Rafel Accessibility Service Connected")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        _isNumberOverlayVisible.value = false
        _indexedScreenElements.value = emptyList()
        instanceRef?.clear()
        instanceRef = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        _isNumberOverlayVisible.value = false
        _indexedScreenElements.value = emptyList()
        instanceRef?.clear()
        instanceRef = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Auto-send is NEVER triggered passively on random accessibility events;
        // it runs only on explicit user send commands with opt-in permission.
        if (_isNumberOverlayVisible.value && event != null) {
            val type = event.eventType
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                type == AccessibilityEvent.TYPE_VIEW_SCROLLED
            ) {
                val now = System.currentTimeMillis()
                if (now - lastAutoScanTimestampMs >= 450L) {
                    lastAutoScanTimestampMs = now
                    runCatching { scanInteractiveElements() }
                }
            }
        }
    }

    override fun onInterrupt() {
        Log.d("RafelAccessibility", "Rafel Accessibility Service Interrupted")
    }
}
