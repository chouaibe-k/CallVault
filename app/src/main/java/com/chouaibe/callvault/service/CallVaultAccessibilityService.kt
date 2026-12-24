package com.chouaibe.callvault.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.chouaibe.callvault.CallVaultApp
import com.chouaibe.callvault.model.CallSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DetectedVoipContext(
    val source: CallSource,
    val callerName: String,
    val timestampMillis: Long
)

/**
 * CallVaultAccessibilityService ("CallVault Audio Helper")
 *
 * Runs persistently 24/7 (bound by Android OS, immune to Motorola battery kills & Doze):
 * 1. Hosts CallRecorderCoordinator directly for un-silenced Android 10–16 call recording.
 * 2. Detects clicks on the Phone Dialer's Speaker / Audio button BEFORE the Dialer switches
 *    the Qualcomm Audio HAL from Speaker -> Earpiece, releasing AudioRecord proactively so
 *    the cellular voice path NEVER mutes!
 * 3. Identifies exact VoIP apps (WhatsApp, Telegram, Messenger, etc.) and caller names.
 */
class CallVaultAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        _isRunning.value = true
        (application as? CallVaultApp)?.recorderCoordinator?.ensureMonitoring("Accessibility 24/7 Host")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return

        // PROACTIVE SPEAKERPHONE MUTE-FIX:
        // Intercept Speaker / Audio button taps inside the Phone Dialer BEFORE the OS switches
        // the Qualcomm PAL voice path from Speaker back to Earpiece!
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && isDialerOrCallUi(pkg)) {
            if (isSpeakerButtonEvent(event)) {
                (application as? CallVaultApp)?.recorderCoordinator
                    ?.preReleaseForSpeakerToggle("Dialer Speaker Toggle")
            }
            return
        }

        val voipSource = CallSource.fromPackage(pkg) ?: return

        val extractedName = extractCallerFromEvent(event) ?: extractCallerFromActiveWindow(pkg)
        val prev = lastVoipContext
        val bestName = when {
            !extractedName.isNullOrBlank() -> extractedName
            prev != null && prev.source == voipSource &&
                (System.currentTimeMillis() - prev.timestampMillis) < 90_000L -> prev.callerName
            else -> ""
        }

        lastVoipContext = DetectedVoipContext(
            source = voipSource,
            callerName = bestName,
            timestampMillis = System.currentTimeMillis()
        )
        (application as? CallVaultApp)?.recorderCoordinator?.onVoipHintFromAccessibility(voipSource, bestName)
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        _isRunning.value = false
        (application as? CallVaultApp)?.recorderCoordinator?.stopMonitoringIfNoHost()
        super.onDestroy()
    }

    private fun isDialerOrCallUi(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("dialer") ||
            lower.contains("incallui") ||
            lower.contains("telecom") ||
            lower.contains("phone") ||
            lower.contains("call")
    }

    private fun isSpeakerButtonEvent(event: AccessibilityEvent): Boolean {
        val combined = buildString {
            event.text?.forEach { append(' ').append(it) }
            event.contentDescription?.let { append(' ').append(it) }
            runCatching {
                event.source?.let { src ->
                    src.text?.let { append(' ').append(it) }
                    src.contentDescription?.let { append(' ').append(it) }
                    src.viewIdResourceName?.let { append(' ').append(it) }
                }
            }
        }.lowercase()

        return combined.contains("speaker") ||
            combined.contains("loudspeaker") ||
            combined.contains("haut-parleur") ||
            combined.contains("haut parleur") ||
            combined.contains("audio_route") ||
            combined.contains("audio route") ||
            combined.contains("earpiece") ||
            combined.contains("handset")
    }

    private fun extractCallerFromEvent(event: AccessibilityEvent): String? {
        val candidates = mutableListOf<String>()
        event.text?.forEach { cs ->
            val s = cs?.toString()?.trim().orEmpty()
            if (isLikelyCallerName(s)) candidates.add(s)
        }
        val desc = event.contentDescription?.toString()?.trim().orEmpty()
        if (isLikelyCallerName(desc)) candidates.add(desc)
        return candidates.firstOrNull()
    }

    private fun extractCallerFromActiveWindow(expectedPkg: String): String? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        if (root.packageName?.toString() != expectedPkg) return null
        val found = mutableListOf<String>()
        collectTexts(root, found, depth = 0)
        return found.firstOrNull { isLikelyCallerName(it) }
    }

    private fun collectTexts(node: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int) {
        if (node == null || depth > 5 || out.size >= 15) return
        val txt = node.text?.toString()?.trim().orEmpty()
        if (txt.isNotBlank()) out.add(txt)
        for (i in 0 until node.childCount) {
            collectTexts(node.getChild(i), out, depth + 1)
        }
    }

    private fun isLikelyCallerName(text: String): Boolean {
        if (text.length !in 2..50) return false
        val lower = text.lowercase()
        val ignored = setOf(
            "whatsapp", "whatsapp business", "telegram", "signal", "messenger", "viber",
            "zoom", "microsoft teams", "google meet", "discord", "line",
            "calling", "calling…", "calling...", "ringing", "ringing…", "ringing...",
            "ongoing voice call", "ongoing video call", "voice call", "video call",
            "whatsapp voice call", "whatsapp video call", "incoming voice call", "incoming video call",
            "end call", "hang up", "mute", "unmute", "speaker", "bluetooth", "add call",
            "end-to-end encrypted", "connected", "connecting", "connecting…", "reconnecting",
            "message", "decline", "answer", "accept", "more options", "back", "minimize",
            "switch camera", "turn on video", "turn off video", "keypad", "hold"
        )
        if (lower in ignored) return false
        if (lower.startsWith("00:") || lower.startsWith("0:") || Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$").matches(text)) {
            return false
        }
        return true
    }

    companion object {
        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        @Volatile
        var lastVoipContext: DetectedVoipContext? = null
            private set

        fun recentVoipContext(maxAgeMs: Long = 90_000L): DetectedVoipContext? {
            val ctx = lastVoipContext ?: return null
            return if ((System.currentTimeMillis() - ctx.timestampMillis) <= maxAgeMs) ctx else null
        }
    }
}
