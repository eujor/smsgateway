package com.eujor.smsgateway.telephony

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.eujor.smsgateway.data.LogStore
import com.eujor.smsgateway.data.SecureConfigStore
import com.eujor.smsgateway.gateway.GatewayApi
import org.json.JSONObject

class UssdAccessibilityService : AccessibilityService() {
    private var lastScreenFingerprint = ""
    private var lastInputFingerprint = ""
    private var scheduledPromptFingerprint = ""
    private var scheduledFinalOkFingerprint = ""
    private var lastFinalOkFingerprint = ""
    private val chainHandler = Handler(Looper.getMainLooper())
    private var sawUssdWindow = false
    private val closeHandler = Handler(Looper.getMainLooper())
    private var closeCheck: Runnable? = null

    override fun onServiceConnected() {
        activeService = this
        serviceInfo = serviceInfo.apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_FOCUSED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            notificationTimeout = 100
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!UssdChainState.isActive()) {
            sawUssdWindow = false
            closeCheck?.let(closeHandler::removeCallbacks)
            closeCheck = null
            chainHandler.removeCallbacksAndMessages(null)
            scheduledPromptFingerprint = ""
            scheduledFinalOkFingerprint = ""
            lastFinalOkFingerprint = ""
            return
        }

        val root = rootInActiveWindow
        val sourcePackage = root?.packageName?.toString().orEmpty().lowercase()
        if (isUssdPackage(sourcePackage)) {
            sawUssdWindow = true
            closeCheck?.let(closeHandler::removeCallbacks)
            closeCheck = null
            if (root != null) processActiveWindow(root)
        } else if (sawUssdWindow && event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            scheduleCloseCheck()
        }
    }

    private fun scheduleCloseCheck() {
        closeCheck?.let(closeHandler::removeCallbacks)
        val currentSession = UssdChainState.sessionId
        closeCheck = Runnable {
            if (!UssdChainState.matches(currentSession)) return@Runnable
            val root = rootInActiveWindow
            val packageName = root?.packageName?.toString().orEmpty().lowercase()
            if (!isUssdPackage(packageName)) {
                val sessionId = UssdChainState.sessionId
                val jobId = UssdChainState.jobId
                val response = UssdResultStore.latest
                val trackingId = UssdChainState.trackingId
                val outcome = UssdResultStore.classifyCarrierOutcome(response)
                UssdChainState.finish("completed")
                UssdResultStore.finish()
                runCatching {
                    GatewayApi.postResult(
                        this, SecureConfigStore.load(this), jobId, sessionId, "ussd", "completed",
                        JSONObject()
                            .put("session_id", sessionId)
                            .put("response", response)
                            .put("last_response", response)
                            .put("session_ended", true)
                            .put("end_reason", "dialog_closed")
                            .put("carrier_outcome", outcome)
                            .put("tracking_id", trackingId)
                    )
                }
                LogStore.append(this, "USSD dialog closed; final carrier response queued (" + outcome + ").")
                sawUssdWindow = false
                lastScreenFingerprint = ""
                lastInputFingerprint = ""
                scheduledPromptFingerprint = ""
                scheduledFinalOkFingerprint = ""
                lastFinalOkFingerprint = ""
            } else if (root != null) {
                processActiveWindow(root)
            }
        }.also { closeHandler.postDelayed(it, 1_500) }
    }

    private fun isUssdPackage(packageName: String): Boolean =
        listOf("phone", "telecom", "dialer", "telephony").any { packageName.contains(it) }

    private fun processActiveWindow(root: AccessibilityNodeInfo) {
        if (!UssdChainState.isActive()) return
        val sourcePackage = root.packageName?.toString().orEmpty().lowercase()
        if (!isUssdPackage(sourcePackage)) return

        val screenText = collectText(root).trim()
        if (screenText.isBlank()) return
        val inputNode = findEditable(root)
        val finalOkButton = if (inputNode == null && UssdChainState.peekNext() == null) {
            findExactOkButton(root)
        } else {
            null
        }
        val isDialog = root.className?.toString()?.contains("dialog", true) == true || finalOkButton != null
        if (inputNode == null && !isDialog) return

        val fingerprint = screenText.hashCode().toString()
        if (fingerprint != lastScreenFingerprint) {
            lastScreenFingerprint = fingerprint
            UssdResultStore.update(screenText)
            runCatching {
                GatewayApi.postResult(
                    this, SecureConfigStore.load(this), UssdChainState.jobId, UssdChainState.sessionId,
                    "ussd", "screen_updated",
                    JSONObject().put("session_id", UssdChainState.sessionId).put("response", screenText).put("tracking_id", UssdChainState.trackingId)
                )
            }
        }

        if (inputNode == null) {
            if (finalOkButton != null) scheduleFinalOkClick(fingerprint)
            return
        }

        if (inputNode != null) {
            val promptFingerprint = fingerprint + ":" + (inputNode.viewIdResourceName ?: "edit")
            if (promptFingerprint != lastInputFingerprint && promptFingerprint != scheduledPromptFingerprint &&
                UssdChainState.peekNext() != null
            ) {
                scheduledPromptFingerprint = promptFingerprint
                chainHandler.postDelayed({
                    if (!UssdChainState.isActive() || promptFingerprint != scheduledPromptFingerprint) return@postDelayed
                    val currentRoot = rootInActiveWindow ?: run { scheduledPromptFingerprint = ""; return@postDelayed }
                    if (!isUssdPackage(currentRoot.packageName?.toString().orEmpty().lowercase())) { scheduledPromptFingerprint = ""; return@postDelayed }
                    val currentText = collectText(currentRoot).trim()
                    val currentInput = findEditable(currentRoot)
                    val currentFingerprint = currentText.hashCode().toString() + ":" + (currentInput?.viewIdResourceName ?: "edit")
                    if (currentFingerprint != promptFingerprint) {
                        scheduledPromptFingerprint = ""
                        return@postDelayed
                    }
                    val editable = currentInput ?: run { scheduledPromptFingerprint = ""; return@postDelayed }
                    val button = findSubmitButton(currentRoot)
                    val nextInput = UssdChainState.peekNext() ?: run { scheduledPromptFingerprint = ""; return@postDelayed }
                    val textSet = editable.performAction(
                        AccessibilityNodeInfo.ACTION_SET_TEXT,
                        Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, nextInput) }
                    )
                    val textVerified = textSet && editable.refresh() && editable.text?.toString() == nextInput
                    val clicked = if (!textVerified) false
                        else if (button != null) button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        else if (android.os.Build.VERSION.SDK_INT >= 30) editable.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                        else false
                    if (clicked) {
                        UssdChainState.takeNext()
                        lastInputFingerprint = promptFingerprint
                        scheduledPromptFingerprint = ""
                        LogStore.append(this, "Submitted next USSD chain item after 2-second pacing; input value redacted.")
                        GatewayApi.postResult(
                            this, SecureConfigStore.load(this), UssdChainState.jobId, UssdChainState.sessionId,
                            "ussd", "input_submitted",
                            JSONObject().put("session_id", UssdChainState.sessionId).put("tracking_id", UssdChainState.trackingId)
                        )
                    } else {
                        LogStore.append(this, "Android did not accept the USSD input action; retrying.")
                        scheduledPromptFingerprint = ""
                        chainHandler.postDelayed({ rootInActiveWindow?.let(::processActiveWindow) }, 500L)
                    }
                }, 2_000L)
            }
        }
    }

    private fun scheduleFinalOkClick(fingerprint: String) {
        if (fingerprint == lastFinalOkFingerprint || fingerprint == scheduledFinalOkFingerprint) return

        val sessionId = UssdChainState.sessionId
        scheduledFinalOkFingerprint = fingerprint
        chainHandler.postDelayed({
            attemptFinalOkClick(sessionId, fingerprint, 0)
        }, 700L)
    }

    private fun attemptFinalOkClick(sessionId: String, fingerprint: String, attempt: Int) {
        if (scheduledFinalOkFingerprint != fingerprint) return
        if (!UssdChainState.matches(sessionId) || UssdChainState.peekNext() != null) {
            scheduledFinalOkFingerprint = ""
            return
        }

        val currentRoot = rootInActiveWindow
        if (currentRoot == null ||
            !isUssdPackage(currentRoot.packageName?.toString().orEmpty().lowercase())
        ) {
            retryFinalOkClick(sessionId, fingerprint, attempt)
            return
        }

        val currentText = collectText(currentRoot).trim()
        if (currentText.hashCode().toString() != fingerprint || findEditable(currentRoot) != null) {
            scheduledFinalOkFingerprint = ""
            return
        }

        val okButton = findExactOkButton(currentRoot)
        if (okButton == null) {
            retryFinalOkClick(sessionId, fingerprint, attempt)
            return
        }

        if (okButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            lastFinalOkFingerprint = fingerprint
            scheduledFinalOkFingerprint = ""
            LogStore.append(this, "Clicked the final USSD OK button after all queued inputs were submitted.")
        } else {
            retryFinalOkClick(sessionId, fingerprint, attempt)
        }
    }

    private fun retryFinalOkClick(sessionId: String, fingerprint: String, attempt: Int) {
        if (attempt < 2) {
            chainHandler.postDelayed({
                attemptFinalOkClick(sessionId, fingerprint, attempt + 1)
            }, 500L)
        } else {
            scheduledFinalOkFingerprint = ""
            LogStore.append(this, "Could not click the final USSD OK button; the dialog remains open.")
        }
    }

    override fun onInterrupt() {
        LogStore.append(this, "USSD accessibility interaction interrupted.")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (activeService === this) activeService = null
        closeCheck?.let(closeHandler::removeCallbacks)
        closeCheck = null
        chainHandler.removeCallbacksAndMessages(null)
        return super.onUnbind(intent)
    }

    private fun collectText(node: AccessibilityNodeInfo): String {
        val output = StringBuilder()
        fun walk(current: AccessibilityNodeInfo) {
            current.text?.toString()?.takeIf { it.isNotBlank() }?.let {
                if (output.isNotEmpty()) output.append('\n')
                output.append(it)
            }
            for (index in 0 until current.childCount) current.getChild(index)?.let(::walk)
        }
        walk(node)
        return output.toString().take(3000)
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable) return node
        for (index in 0 until node.childCount) {
            val found = node.getChild(index)?.let(::findEditable)
            if (found != null) return found
        }
        return null
    }

    private fun findSubmitButton(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val submitLabels = listOf("send response", "send", "reply", "submit", "continue", "respond", "answer", "go", "yes", "ok")
        return findButtonByLabel(node) { label ->
            !isNegativeActionLabel(label) && submitLabels.any { label.contains(it) }
        }
    }

    private fun findExactOkButton(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return findButtonByLabel(node) { label ->
            label.trim().lowercase() == "ok" || label.trim().lowercase() == "okay"
        }
    }

    private fun findButtonByLabel(
        root: AccessibilityNodeInfo,
        matchesLabel: (String) -> Boolean
    ): AccessibilityNodeInfo? {
        fun walk(current: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val labels = listOf(
                current.text?.toString().orEmpty().trim().lowercase(),
                current.contentDescription?.toString().orEmpty().trim().lowercase()
            ).filter { it.isNotBlank() }

            if (labels.any(matchesLabel)) {
                var candidate: AccessibilityNodeInfo? = current
                while (candidate != null && candidate != root) {
                    val candidateLabel = (
                        candidate.text?.toString().orEmpty() + " " +
                            candidate.contentDescription?.toString().orEmpty()
                        ).trim().lowercase()

                    if (isNegativeActionLabel(candidateLabel)) break
                    if (candidate.isClickable && !candidate.isEditable) return candidate
                    candidate = candidate.parent
                }
            }

            for (index in 0 until current.childCount) {
                val child = current.getChild(index) ?: continue
                val result = walk(child)
                if (result != null) return result
            }
            return null
        }

        return walk(root)
    }

    private fun isNegativeActionLabel(label: String): Boolean {
        val normalized = label.trim().lowercase()
        return listOf("cancel", "close", "back", "dismiss", "no").any { negative ->
            normalized == negative ||
                normalized.startsWith("$negative ") ||
                normalized.endsWith(" $negative") ||
                normalized.contains(" $negative ")
        }
    }

    companion object {
        @Volatile private var activeService: UssdAccessibilityService? = null

        fun submitInput(sessionId: String, input: String) {
            require(UssdChainState.matches(sessionId)) { "No active USSD session matches this session_id." }
            UssdChainState.enqueue(input)
            activeService?.let { service ->
                Handler(Looper.getMainLooper()).post {
                    service.lastInputFingerprint = ""
                    service.scheduledPromptFingerprint = ""
                    service.rootInActiveWindow?.let(service::processActiveWindow)
                }
            }
        }

        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, UssdAccessibilityService::class.java).flattenToString()
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }
}
