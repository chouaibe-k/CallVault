package com.chouaibe.callvault.service

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.Person
import android.os.Build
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
    val timestampMillis: Long,
    val isConfirmedCall: Boolean = false,
    val isActiveConnectedCall: Boolean = false,
    val isRingingOrDialing: Boolean = false
)

/**
 * CallVaultAccessibilityService ("CallVault Audio Helper")
 *
 * Runs persistently 24/7 (bound by Android OS, immune to Motorola battery kills & Doze):
 * 1. Hosts CallRecorderCoordinator directly for un-silenced Android 10–16 call recording.
 * 2. Detects clicks on the Phone Dialer's Speaker / Audio button to trigger immediate route check.
 * 3. Extracts exact VoIP callee names across WhatsApp, WhatsApp Business, Telegram, Signal,
 *    Messenger, Viber, Teams, Zoom, Meet, Discord, LINE, Instagram, IMO, Botim, etc. from BOTH:
 *    - Android CallStyle / ongoing call notifications (works even with screen off or app minimized!)
 *    - Deep multi-window accessibility trees (prioritizing caller/contact/header view IDs).
 */
class CallVaultAccessibilityService : AccessibilityService() {

    private data class ScoredCandidate(
        val name: String,
        val priority: Int
    )

    private data class WindowScanResult(
        val callerName: String?,
        val hasCallIndicator: Boolean,
        val isActiveConnectedCall: Boolean = false,
        val isRingingOrDialing: Boolean = false
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        _isRunning.value = true
        (application as? CallVaultApp)?.recorderCoordinator?.ensureMonitoring("Accessibility 24/7 Host")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return

        // PROACTIVE SPEAKERPHONE CHECK + DIALER PICKUP PHASE TRACKING:
        if (isDialerOrCallUi(pkg)) {
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                if (isSpeakerButtonEvent(event)) {
                    (application as? CallVaultApp)?.recorderCoordinator
                        ?.preReleaseForSpeakerToggle("Dialer Speaker Toggle")
                }
                return
            }
            val dialerScan = extractCallerFromWindows(pkg, forceCallMode = false)
            if (dialerScan.isRingingOrDialing || dialerScan.isActiveConnectedCall) {
                (application as? CallVaultApp)?.recorderCoordinator
                    ?.onCallScreenPhaseUpdate(
                        source = CallSource.CELLULAR,
                        isRingingOrDialing = dialerScan.isRingingOrDialing,
                        isConnectedWithTimer = dialerScan.isActiveConnectedCall
                    )
            }
            return
        }

        val voipSource = CallSource.fromPackage(pkg) ?: return
        val now = System.currentTimeMillis()
        val prev = lastVoipContext

        // Layer 1: Notification CallStyle / ongoing VoIP call notification
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val notifInfo = extractCallerFromNotification(event)
            if (notifInfo != null) {
                val (notifCaller, isOngoingConnected) = notifInfo
                lastVoipContext = DetectedVoipContext(
                    source = voipSource,
                    callerName = notifCaller,
                    timestampMillis = now,
                    isConfirmedCall = true,
                    isActiveConnectedCall = isOngoingConnected,
                    isRingingOrDialing = !isOngoingConnected
                )
                (application as? CallVaultApp)?.recorderCoordinator
                    ?.onVoipHintFromAccessibility(
                        source = voipSource,
                        callerName = notifCaller,
                        isConfirmedCall = true,
                        isActiveConnectedCall = isOngoingConnected,
                        isRingingOrDialing = !isOngoingConnected
                    )
            }
            return
        }

        // Layer 2: Event payload + Deep multi-window scan
        val classHint = event.className?.toString().orEmpty().lowercase()
        val classLooksLikeCall = looksLikeCallClassName(classHint)
        val windowScan = extractCallerFromWindows(pkg, classLooksLikeCall)
        val isConfirmed = classLooksLikeCall || windowScan.hasCallIndicator
        val isConnected = windowScan.isActiveConnectedCall
        val isRinging = windowScan.isRingingOrDialing

        val extractedName = windowScan.callerName ?: extractCallerFromEvent(event)

        // Do not overwrite a fresh confirmed call caller name with an unconfirmed browse screen
        val prevFreshSameApp = prev != null &&
            prev.source == voipSource &&
            (now - prev.timestampMillis) < 90_000L

        val bestName = when {
            !extractedName.isNullOrBlank() && (isConfirmed || !prevFreshSameApp || !prev.isConfirmedCall || prev.callerName.isBlank()) ->
                extractedName
            prevFreshSameApp && prev.callerName.isNotBlank() -> prev.callerName
            else -> ""
        }

        val bestConfirmed = isConfirmed || (prevFreshSameApp && prev.isConfirmedCall && bestName == prev.callerName)

        lastVoipContext = DetectedVoipContext(
            source = voipSource,
            callerName = bestName,
            timestampMillis = now,
            isConfirmedCall = bestConfirmed,
            isActiveConnectedCall = isConnected,
            isRingingOrDialing = isRinging
        )
        (application as? CallVaultApp)?.recorderCoordinator
            ?.onVoipHintFromAccessibility(
                source = voipSource,
                callerName = bestName,
                isConfirmedCall = bestConfirmed,
                isActiveConnectedCall = isConnected,
                isRingingOrDialing = isRinging
            )
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        _isRunning.value = false
        (application as? CallVaultApp)?.recorderCoordinator?.stopMonitoringIfNoHost()
        super.onDestroy()
    }

    internal fun scanLiveWindowsForVoip(preferredSource: CallSource?): DetectedVoipContext? {
        val now = System.currentTimeMillis()
        val roots = collectVoipRoots(preferredSource)
        if (roots.isEmpty()) return null

        var bestFallback: DetectedVoipContext? = null
        for ((src, root) in roots) {
            val scan = scanNodeTree(root, forceCallMode = false)
            val name = scan.callerName.orEmpty()
            if (scan.hasCallIndicator && (name.isNotBlank() || scan.isActiveConnectedCall)) {
                val ctx = DetectedVoipContext(
                    source = src,
                    callerName = name,
                    timestampMillis = now,
                    isConfirmedCall = true,
                    isActiveConnectedCall = scan.isActiveConnectedCall
                )
                lastVoipContext = ctx
                return ctx
            }
            if (name.isNotBlank() && bestFallback == null) {
                bestFallback = DetectedVoipContext(
                    source = src,
                    callerName = name,
                    timestampMillis = now,
                    isConfirmedCall = scan.hasCallIndicator,
                    isActiveConnectedCall = scan.isActiveConnectedCall
                )
            } else if (bestFallback == null) {
                bestFallback = DetectedVoipContext(
                    source = src,
                    callerName = "",
                    timestampMillis = now,
                    isConfirmedCall = scan.hasCallIndicator,
                    isActiveConnectedCall = scan.isActiveConnectedCall
                )
            }
        }
        if (bestFallback != null && bestFallback.callerName.isNotBlank()) {
            lastVoipContext = bestFallback
        }
        return bestFallback
    }

    private fun collectVoipRoots(preferredSource: CallSource?): List<Pair<CallSource, AccessibilityNodeInfo>> {
        val result = mutableListOf<Pair<CallSource, AccessibilityNodeInfo>>()
        val seenPackages = mutableSetOf<String>()

        fun considerRoot(root: AccessibilityNodeInfo?) {
            if (root == null) return
            val pkg = root.packageName?.toString() ?: return
            val src = CallSource.fromPackage(pkg) ?: return
            if (preferredSource != null && preferredSource != CallSource.OTHER_VOIP && src != preferredSource) {
                return
            }
            val key = "$pkg#${root.windowId}"
            if (seenPackages.add(key)) {
                result.add(src to root)
            }
        }

        runCatching {
            windows?.forEach { win ->
                considerRoot(win?.root)
            }
        }
        runCatching { considerRoot(rootInActiveWindow) }

        return result
    }

    private fun isDialerOrCallUi(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("dialer") ||
            lower.contains("incallui") ||
            lower.contains("telecom") ||
            lower.contains("phone") ||
            lower.contains("call")
    }

    private fun looksLikeCallClassName(lowerClass: String): Boolean =
        isCallActivityClassName(lowerClass)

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

    private fun extractCallerFromNotification(event: AccessibilityEvent): Pair<String, Boolean>? {
        val notif = event.parcelableData as? Notification
        val extras = notif?.extras

        val eventTexts = event.text?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotBlank() }.orEmpty()
        val extraText = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val extraSubText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        val extraBigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val extraTitle = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val extraConvTitle = extras?.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString().orEmpty()

        val allLower = buildString {
            append(extraTitle).append(' ')
            append(extraConvTitle).append(' ')
            append(extraText).append(' ')
            append(extraSubText).append(' ')
            append(extraBigText).append(' ')
            eventTexts.forEach { append(it).append(' ') }
        }.lowercase()

        val actionTitles = notif?.actions?.mapNotNull { it?.title?.toString()?.lowercase() }.orEmpty()
        val hasHangupOrMute = actionTitles.any { title ->
            title.contains("hang up") || title.contains("end call") || title.contains("mute") || title.contains("speaker")
        }
        val hasCallAction = hasHangupOrMute || actionTitles.any { title ->
            title.contains("decline") || title.contains("answer")
        }
        val isOngoing = ((notif?.flags ?: 0) and Notification.FLAG_ONGOING_EVENT) != 0
        val hasTimer = Regex("\\b\\d{1,2}:\\d{2}(:\\d{2})?\\b").containsMatchIn(allLower)

        val isCallNotif = (notif?.category == Notification.CATEGORY_CALL) ||
            hasCallAction ||
            (isOngoing && (hasCallKeyword(allLower) || hasTimer)) ||
            hasCallKeyword(allLower)

        if (!isCallNotif) return null

        val isOngoingConnected = isOngoing && (
            hasTimer ||
                hasHangupOrMute ||
                allLower.contains("ongoing") ||
                allLower.contains("tap to return") ||
                allLower.contains("return to call") ||
                allLower.contains("in call")
            )

        var resolvedName = ""

        // 1. Android 12+ CallStyle Person (most authoritative source on WhatsApp/Messenger/Telegram/Viber)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && extras != null) {
            @Suppress("DEPRECATION")
            val person = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    extras.getParcelable(Notification.EXTRA_CALL_PERSON, Person::class.java)
                } else {
                    extras.getParcelable(Notification.EXTRA_CALL_PERSON) as? Person
                }
            }.getOrNull()
            val personName = cleanCallerName(person?.name?.toString().orEmpty())
            if (isLikelyCallerName(personName)) resolvedName = personName
        }

        // 2. Notification EXTRA_TITLE / EXTRA_CONVERSATION_TITLE / EXTRA_TEXT
        if (resolvedName.isBlank()) {
            for (raw in listOf(extraTitle, extraConvTitle, extraText)) {
                val cleaned = cleanCallerName(raw)
                if (isLikelyCallerName(cleaned)) {
                    resolvedName = cleaned
                    break
                }
            }
        }

        // 3. Fallback to AccessibilityEvent notification texts
        if (resolvedName.isBlank()) {
            for (raw in eventTexts) {
                val cleaned = cleanCallerName(raw)
                if (isLikelyCallerName(cleaned)) {
                    resolvedName = cleaned
                    break
                }
            }
        }

        return if (resolvedName.isNotBlank() || isOngoingConnected) {
            resolvedName to isOngoingConnected
        } else {
            null
        }
    }

    private fun extractCallerFromEvent(event: AccessibilityEvent): String? {
        val candidates = mutableListOf<String>()
        event.text?.forEach { cs ->
            val cleaned = cleanCallerName(cs?.toString().orEmpty())
            if (isLikelyCallerName(cleaned)) candidates.add(cleaned)
        }
        val desc = cleanCallerName(event.contentDescription?.toString().orEmpty())
        if (isLikelyCallerName(desc)) candidates.add(desc)
        return candidates.firstOrNull()
    }

    private fun extractCallerFromWindows(expectedPkg: String, forceCallMode: Boolean): WindowScanResult {
        val matchingRoots = mutableListOf<AccessibilityNodeInfo>()
        val seenIds = mutableSetOf<Int>()

        runCatching {
            windows?.forEach { win ->
                val root = win?.root ?: return@forEach
                if (root.packageName?.toString() == expectedPkg && seenIds.add(root.windowId)) {
                    matchingRoots.add(root)
                }
            }
        }
        runCatching {
            val active = rootInActiveWindow
            if (active != null && active.packageName?.toString() == expectedPkg && seenIds.add(active.windowId)) {
                matchingRoots.add(active)
            }
        }

        var fallback: WindowScanResult? = null
        for (root in matchingRoots) {
            val scan = scanNodeTree(root, forceCallMode)
            if (scan.isActiveConnectedCall || (scan.hasCallIndicator && !scan.callerName.isNullOrBlank())) {
                return scan
            }
            if (fallback == null || (fallback.callerName.isNullOrBlank() && !scan.callerName.isNullOrBlank())) {
                fallback = scan
            }
        }
        return fallback ?: WindowScanResult(null, forceCallMode, false)
    }

    private fun scanNodeTree(root: AccessibilityNodeInfo, forceCallMode: Boolean): WindowScanResult {
        val candidates = mutableListOf<ScoredCandidate>()
        var hasCallIndicator = forceCallMode
        var hasCallControls = false
        var hasLiveTimer = false
        var hasRingingOrDialingText = false
        val visited = intArrayOf(0)

        fun walk(node: AccessibilityNodeInfo?, depth: Int, insideList: Boolean) {
            if (node == null || depth > 14 || visited[0] >= 120) return
            visited[0]++

            val cls = node.className?.toString().orEmpty().lowercase()
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()
            val rawText = node.text?.toString()?.trim().orEmpty()
            val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()

            if (!hasCallIndicator) {
                if (hasCallUiIndicator(rawText) || hasCallUiIndicator(rawDesc) || hasCallViewId(viewId)) {
                    hasCallIndicator = true
                }
            }
            if (!hasRingingOrDialingText && !insideList) {
                val lText = rawText.lowercase()
                if (
                    lText == "calling" || lText == "calling…" || lText == "calling..." ||
                    lText == "ringing" || lText == "ringing…" || lText == "ringing..." ||
                    lText == "dialing" || lText == "dialing…" || lText == "dialing..." ||
                    lText == "dialling" || lText == "dialling…" || lText == "dialling..." ||
                    lText == "connecting" || lText == "connecting…" || lText == "connecting..." ||
                    lText == "appel en cours" || lText == "sonnerie"
                ) {
                    hasRingingOrDialingText = true
                }
            }
            if (!hasCallControls) {
                val lText = rawText.lowercase()
                val lDesc = rawDesc.lowercase()
                if (
                    lText == "end call" || lDesc.contains("end call") || lText == "hang up" || lDesc.contains("hang up") ||
                    lText == "mute" || lDesc == "mute" || lText == "unmute" || lDesc == "unmute" ||
                    isCallControlViewId(viewId)
                ) {
                    hasCallControls = true
                }
            }
            if (!hasLiveTimer && !insideList) {
                if (
                    Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$").matches(rawText) &&
                    !rawText.contains("am", ignoreCase = true) &&
                    !rawText.contains("pm", ignoreCase = true)
                ) {
                    hasLiveTimer = true
                }
            }

            val isListContainer = cls.contains("recyclerview") || cls.contains("listview")
            val nextInsideList = insideList || isListContainer

            // Avoid picking random contact rows from chat lists unless we know we're on a call screen
            val allowCandidate = !nextInsideList || hasCallIndicator
            val isButton = cls.contains("button") || cls.contains("imagebutton") || cls.contains("switch")

            if (allowCandidate && !isButton) {
                val idPriority = scoreViewId(viewId)
                if (rawText.isNotBlank()) {
                    val cleaned = cleanCallerName(rawText)
                    if (isLikelyCallerName(cleaned)) {
                        val score = if (idPriority > 0) idPriority else 50 - depth.coerceAtMost(20)
                        candidates.add(ScoredCandidate(cleaned, score))
                    }
                }
                if (rawDesc.isNotBlank() && rawDesc != rawText) {
                    val cleaned = cleanCallerName(rawDesc)
                    if (isLikelyCallerName(cleaned)) {
                        val score = if (idPriority > 0) idPriority - 5 else 25 - depth.coerceAtMost(15)
                        candidates.add(ScoredCandidate(cleaned, score))
                    }
                }
            }

            val childCount = node.childCount.coerceAtMost(32)
            for (i in 0 until childCount) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                walk(child, depth + 1, nextInsideList)
            }
        }

        walk(root, depth = 0, insideList = false)
        val best = candidates.maxByOrNull { it.priority }?.name
        val isRinging = hasRingingOrDialingText && !hasLiveTimer
        val isConnected = hasCallControls && (hasLiveTimer || (forceCallMode && !hasRingingOrDialingText))
        return WindowScanResult(best, hasCallIndicator || hasCallControls, isConnected, isRinging)
    }

    private fun scoreViewId(lowerViewId: String): Int {
        if (lowerViewId.isBlank()) return 0
        val idPart = lowerViewId.substringAfterLast('/')
        if (
            idPart.contains("search") || idPart.contains("tab") || idPart.contains("badge") ||
            idPart.contains("btn") || idPart.contains("button") || idPart.contains("icon") ||
            idPart.contains("timer") || idPart.contains("duration") || idPart.contains("status") ||
            idPart.contains("mute") || idPart.contains("speaker") || idPart.contains("bottom")
        ) {
            return 0
        }
        return when {
            idPart.contains("caller") || idPart.contains("callee") ||
                idPart.contains("voip_contact") || idPart.contains("call_name") ||
                idPart.contains("peer_name") || idPart.contains("participant_name") -> 120
            idPart.contains("conversation_contact") || idPart.contains("contact_name") ||
                idPart.contains("display_name") || idPart.contains("user_name") ||
                idPart.contains("profile_name") -> 105
            idPart.contains("name") || idPart.contains("title") || idPart.contains("header") -> 90
            else -> 0
        }
    }

    private fun hasCallViewId(lowerViewId: String): Boolean {
        if (lowerViewId.isBlank()) return false
        val idPart = lowerViewId.substringAfterLast('/')
        return idPart.contains("voip") ||
            idPart.contains("call_controls") ||
            idPart.contains("end_call") ||
            idPart.contains("mute_btn") ||
            idPart.contains("speaker_btn") ||
            idPart.contains("call_status") ||
            idPart.contains("call_duration") ||
            idPart.contains("call_timer") ||
            idPart.contains("hangup")
    }

    private fun hasCallUiIndicator(text: String): Boolean {
        if (text.isBlank()) return false
        val lower = text.lowercase()
        return hasCallKeyword(lower) ||
            lower == "mute" ||
            lower == "unmute" ||
            lower == "speaker" ||
            lower == "end call" ||
            lower == "hang up" ||
            lower == "end-to-end encrypted" ||
            lower == "ringing" ||
            lower == "ringing…" ||
            lower == "ringing..." ||
            lower == "calling" ||
            lower == "calling…" ||
            lower == "calling..." ||
            Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$").matches(text.trim())
    }

    private fun hasCallKeyword(lower: String): Boolean {
        return lower.contains("voice call") ||
            lower.contains("video call") ||
            lower.contains("audio call") ||
            lower.contains("ongoing call") ||
            lower.contains("incoming call") ||
            lower.contains("outgoing call") ||
            lower.contains("whatsapp call") ||
            lower.contains("telegram call") ||
            lower.contains("messenger call") ||
            lower.contains("viber call") ||
            lower.contains("signal call") ||
            lower.contains("return to call") ||
            lower.contains("tap to return") ||
            lower.contains("calling…") ||
            lower.contains("calling...") ||
            lower.contains("ringing…") ||
            lower.contains("ringing...") ||
            lower.contains("end call") ||
            lower.contains("hang up")
    }

    companion object {
        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        @Volatile
        private var activeInstance: CallVaultAccessibilityService? = null

        @Volatile
        var lastVoipContext: DetectedVoipContext? = null
            private set

        fun recentVoipContext(maxAgeMs: Long = 90_000L): DetectedVoipContext? {
            val ctx = lastVoipContext ?: return null
            return if ((System.currentTimeMillis() - ctx.timestampMillis) <= maxAgeMs) ctx else null
        }

        fun clearLastVoipContext() {
            lastVoipContext = null
        }

        /**
         * Actively inspects all visible windows of VoIP apps right now (main call screen,
         * PiP, floating bubble, lockscreen overlay) to grab the callee name on demand.
         * IMPORTANT: When falling back to cached context (no live VoIP window visible),
         * always force isActiveConnectedCall = false so an ended call never re-triggers recording!
         */
        fun scanActiveVoipCallerNow(preferredSource: CallSource? = null): DetectedVoipContext? {
            val svc = activeInstance
            val live = svc?.let { runCatching { it.scanLiveWindowsForVoip(preferredSource) }.getOrNull() }
            if (live != null) return live
            return recentVoipContext(maxAgeMs = 30_000L)?.copy(isActiveConnectedCall = false)
        }

        internal fun isCallActivityClassName(className: String): Boolean {
            val simple = className.trim().lowercase().substringAfterLast('.')
            if (simple.isBlank()) return false
            return simple.contains("voip") ||
                simple.contains("incall") ||
                simple.contains("callactivity") ||
                simple.contains("callscreen") ||
                simple.contains("callfragment") ||
                simple.contains("calling") ||
                simple.contains("rtc") ||
                simple.contains("ringing") ||
                simple.contains("meeting") ||
                simple.contains("conference")
        }

        internal fun isCallControlViewId(fullViewId: String): Boolean {
            val idPart = fullViewId.trim().lowercase().substringAfterLast('/')
            if (idPart.isBlank()) return false
            return idPart.contains("end_call") ||
                idPart.contains("hangup") ||
                idPart.contains("hang_up") ||
                idPart.contains("call_controls") ||
                idPart.contains("mute_btn") ||
                idPart.contains("voip_call") ||
                idPart.contains("decline_call") ||
                idPart.contains("answer_call")
        }

        internal fun cleanCallerName(raw: String): String {
            var s = raw.trim().replace(Regex("\\s+"), " ")
            if (s.isBlank()) return ""

            val prefixes = listOf(
                "whatsapp voice call with ",
                "whatsapp video call with ",
                "whatsapp call with ",
                "ongoing voice call with ",
                "ongoing video call with ",
                "ongoing call with ",
                "incoming voice call from ",
                "incoming video call from ",
                "incoming call from ",
                "outgoing voice call to ",
                "outgoing video call to ",
                "outgoing call to ",
                "return to call with ",
                "voice call with ",
                "video call with ",
                "audio call with ",
                "call with ",
                "calling ",
                "profile photo of ",
                "contact photo of "
            )
            val lower = s.lowercase()
            for (prefix in prefixes) {
                if (lower.startsWith(prefix)) {
                    s = s.substring(prefix.length).trim()
                    break
                }
            }

            // Strip trailing call status fragments like " • Calling" or " - Voice call"
            s = s.replace(
                Regex("\\s*[•|\\-–—]\\s*(calling|ringing|connecting|voice call|video call|ongoing|in call).*$", RegexOption.IGNORE_CASE),
                ""
            ).trim()

            return s
        }

        internal fun isLikelyCallerName(text: String): Boolean {
            val trimmed = text.trim()
            if (trimmed.length !in 2..60) return false
            if (!trimmed.any { it.isLetterOrDigit() }) return false
            if (trimmed.all { it.isDigit() } && trimmed.length < 4) return false

            val lower = trimmed.lowercase()
            val ignored = setOf(
                // App names
                "whatsapp", "whatsapp business", "telegram", "signal", "messenger", "viber",
                "zoom", "microsoft teams", "teams", "google meet", "meet", "discord", "line",
                "facebook", "instagram", "skype", "imo", "botim", "slack", "wechat",
                // Call states
                "calling", "calling…", "calling...", "ringing", "ringing…", "ringing...",
                "dialing", "dialing…", "dialing...", "connecting", "connecting…", "connecting...",
                "reconnecting", "reconnecting…", "connected", "on hold", "hold", "paused",
                "ended", "call ended", "missed call", "in a call", "call in progress",
                "ongoing call", "ongoing voice call", "ongoing video call",
                "voice call", "video call", "audio call", "group call", "group voice call", "group video call",
                "whatsapp call", "whatsapp voice call", "whatsapp video call", "whatsapp audio call",
                "telegram call", "messenger call", "viber call", "signal call",
                "incoming call", "incoming voice call", "incoming video call",
                "outgoing call", "outgoing voice call", "outgoing video call",
                "encrypted", "end-to-end encrypted",
                "tap to return to call", "return to call", "back to call", "tap to return",
                // Call controls
                "end call", "hang up", "mute", "unmute", "microphone", "mic",
                "speaker", "speakerphone", "loudspeaker", "earpiece", "bluetooth", "audio",
                "add call", "add people", "add person", "add participant", "invite",
                "more", "more options", "options", "back", "navigate up", "close",
                "minimize", "maximize", "flip", "flip camera", "switch camera", "camera",
                "turn on video", "turn off video", "video", "keypad", "dialpad",
                "message", "chat", "send message", "decline", "reject", "answer", "accept",
                "reply", "share", "share screen", "record", "effects", "filters", "reactions",
                "raise hand", "leave", "join", "participants", "people", "info", "details", "settings",
                // Non-call app tabs / chrome
                "chats", "calls", "updates", "communities", "status", "channels", "stories",
                "contacts", "search", "ask meta ai or search", "meta ai", "archived",
                "favorites", "favourites", "unread", "groups", "all", "new call", "new chat",
                "new group", "recent", "recents", "missed", "notifications", "profile",
                "menu", "home", "discover", "inbox", "active", "online", "offline",
                "last seen", "typing", "typing...", "typing…", "yesterday", "today", "just now", "now"
            )
            if (lower in ignored) return false

            val badSubstrings = listOf(
                "end-to-end", "encrypted", "tap to return", "return to call",
                "last seen", "swipe up", "slide to answer", "remind me",
                "message instead", "poor connection", "reconnecting", "ask meta ai",
                "whatsapp voice call", "whatsapp video call", "incoming voice call",
                "incoming video call", "outgoing voice call", "outgoing video call",
                "ongoing voice call", "ongoing video call", "unread message"
            )
            if (badSubstrings.any { lower.contains(it) }) return false

            // Reject call timers (00:12, 1:05:33) and clock timestamps (12:45 PM, 09:30)
            if (Regex("^\\d{1,2}:\\d{2}(:\\d{2})?(\\s*(am|pm))?$", RegexOption.IGNORE_CASE).matches(trimmed)) {
                return false
            }
            return true
        }
    }
}

