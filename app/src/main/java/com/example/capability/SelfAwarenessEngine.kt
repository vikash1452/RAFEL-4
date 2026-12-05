package com.example.capability

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.example.ai.router.AIModelManager
import com.example.composio.ComposioManager
import com.example.voice.RafelLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.Normalizer
import java.util.Locale

/**
 * Phase 2 Self-Awareness Engine for RAFEL.
 *
 * Continuously inspects registered capabilities, evaluates dynamic status against live
 * permissions/API keys/connectivity/settings, reacts to state changes, detects capability
 * questions accurately, and grounds both offline self-inspection and Gemini AI Brain prompts.
 */
class SelfAwarenessEngine private constructor(context: Context) {

    private val appContext: Context = context.applicationContext ?: context
    val registry: CapabilityRegistry = CapabilityRegistry(appContext)
    val permissionChecker: PermissionChecker get() = registry.permissionChecker

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val _report = MutableStateFlow(registry.evaluateAll())
    val report: StateFlow<SelfAwarenessReport> = _report.asStateFlow()

    @Volatile
    private var networkCallbackRegistered = false

    init {
        observeStateChanges()
        registerConnectivityListener()
    }

    private fun observeStateChanges() {
        val aiManager = AIModelManager.getInstance(appContext)
        val composioManager = ComposioManager.getInstance(appContext)
        scope.launch {
            combine(
                aiManager.healthMonitor.isOnline,
                aiManager.cloudInferenceEnabled,
                composioManager.state
            ) { _, _, _ -> Unit }
                .collect {
                    refresh()
                }
        }
    }

    private fun registerConnectivityListener() {
        if (networkCallbackRegistered) return
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    refresh()
                }

                override fun onLost(network: Network) {
                    refresh()
                }
            })
            networkCallbackRegistered = true
        }.onFailure { e ->
            RafelLogger.logDiagnostic("SelfAwarenessEngine Connectivity callback skipped: ${e.message}")
        }
    }

    fun refresh(): SelfAwarenessReport {
        val updated = registry.evaluateAll()
        _report.value = updated
        return updated
    }

    fun getCapabilityStatus(id: String): EvaluatedCapability? =
        refresh().findById(id)

    /**
     * Finds capabilities specifically referenced by the user's question (e.g., WhatsApp, Camera, SOS).
     */
    fun matchCapabilitiesInQuery(query: String, currentReport: SelfAwarenessReport = _report.value): List<EvaluatedCapability> {
        val clean = normalize(query)
        return currentReport.capabilities.filter { cap ->
            cap.definition.keywords.any { kw ->
                containsWordOrPhrase(clean, normalize(kw))
            } || containsWordOrPhrase(clean, normalize(cap.name))
        }
    }

    /**
     * Dynamically constructs an honest, live-state answer from [SelfAwarenessReport].
     * Never uses hardcoded feature claims — every capability status is read directly from live evaluation.
     */
    fun answerCapabilityQuery(query: String): String {
        val liveReport = refresh()
        val hindiStyle = isHindiOrHinglish(query)
        val targeted = matchCapabilitiesInQuery(query, liveReport)

        // If the user asked about specific capabilities (e.g. WhatsApp or Camera), answer with exact live status
        val broadOverviewRequested = isBroadCapabilityOverviewQuery(query)
        if (targeted.isNotEmpty() && !broadOverviewRequested) {
            return formatTargetedAnswer(targeted, liveReport, hindiStyle)
        }

        return formatOverviewAnswer(liveReport, hindiStyle)
    }

    /**
     * Compact, grounded inventory injected into Gemini REST & Gemini Live prompts so the AI Brain
     * knows exact live capability statuses without hallucinating disabled or unimplemented tools.
     */
    fun buildCapabilityContextForAi(query: String? = null): String {
        val liveReport = refresh()
        val targeted = if (!query.isNullOrBlank()) matchCapabilitiesInQuery(query, liveReport) else emptyList()
        return buildString {
            append("RAFEL LIVE SELF-AWARENESS SNAPSHOT (AUTHORITATIVE — NEVER CLAIM AN UNAVAILABLE FEATURE WORKS NOW):\n")
            append("Internet: ${if (liveReport.isInternetAvailable) "ONLINE" else "OFFLINE"} | ")
            append("Gemini Key: ${if (liveReport.isGeminiApiKeyConfigured) "CONFIGURED" else "MISSING"} | ")
            append("Cloud AI: ${if (liveReport.isCloudInferenceEnabled) "ENABLED" else "DISABLED"}\n")

            if (targeted.isNotEmpty()) {
                append("DIRECTLY ASKED CAPABILITIES:\n")
                targeted.forEach { cap ->
                    append("- ${cap.name} [${cap.status.name}]: ${cap.statusReason}\n")
                }
            }

            val availableNames = liveReport.availableCapabilities.joinToString(", ") { it.name }
            append("AVAILABLE NOW (${liveReport.availableCapabilities.size}): ${availableNames.ifBlank { "None" }}\n")

            if (liveReport.needsPermissionCapabilities.isNotEmpty()) {
                append("NEEDS PERMISSION: ")
                append(
                    liveReport.needsPermissionCapabilities.joinToString("; ") { cap ->
                        val missing = cap.missingPermissions.joinToString("+") { it.label }
                        "${cap.name} (missing: $missing)"
                    }
                )
                append("\n")
            }

            if (liveReport.needsApiKeyCapabilities.isNotEmpty()) {
                append("NEEDS API KEY: ")
                append(liveReport.needsApiKeyCapabilities.joinToString(", ") { "${it.name} (${it.definition.apiKeyName})" })
                append("\n")
            }

            if (liveReport.needsInternetCapabilities.isNotEmpty()) {
                append("NEEDS INTERNET: ")
                append(liveReport.needsInternetCapabilities.joinToString(", ") { it.name })
                append("\n")
            }

            if (liveReport.setupRequiredCapabilities.isNotEmpty() || liveReport.temporarilyUnavailableCapabilities.isNotEmpty()) {
                val combined = liveReport.setupRequiredCapabilities + liveReport.temporarilyUnavailableCapabilities
                append("SETUP/TOGGLE REQUIRED: ")
                append(combined.joinToString("; ") { "${it.name} [${it.status.name}: ${it.statusReason}]" })
                append("\n")
            }

            if (liveReport.notImplementedCapabilities.isNotEmpty()) {
                append("NOT IMPLEMENTED: ")
                append(liveReport.notImplementedCapabilities.joinToString(", ") { it.name })
            }
        }.trim()
    }

    private fun formatTargetedAnswer(
        targeted: List<EvaluatedCapability>,
        report: SelfAwarenessReport,
        hindiStyle: Boolean
    ): String {
        return buildString {
            targeted.forEachIndexed { index, cap ->
                if (index > 0) append("\n\n")
                when (cap.status) {
                    CapabilityStatus.AVAILABLE -> {
                        if (hindiStyle) {
                            append("Haan, ${cap.name} abhi AVAILABLE hai. ${cap.statusReason}")
                        } else {
                            append("Yes, ${cap.name} is currently AVAILABLE. ${cap.statusReason}")
                        }
                    }
                    CapabilityStatus.NEEDS_PERMISSION -> {
                        val missing = cap.missingPermissions.joinToString(", ") { it.label }
                        if (hindiStyle) {
                            append("Abhi ${cap.name} directly kaam nahi kar sakta kyunki permission missing hai ($missing). ${cap.statusReason} ${cap.remediationHint}")
                        } else {
                            append("${cap.name} currently NEEDS_PERMISSION ($missing). ${cap.statusReason} ${cap.remediationHint}")
                        }
                    }
                    CapabilityStatus.NEEDS_API_KEY -> {
                        if (hindiStyle) {
                            append("${cap.name} ke liye ${cap.definition.apiKeyName} zaroori hai (NEEDS_API_KEY). ${cap.remediationHint}")
                        } else {
                            append("${cap.name} status is NEEDS_API_KEY (${cap.definition.apiKeyName} missing). ${cap.remediationHint}")
                        }
                    }
                    CapabilityStatus.NEEDS_INTERNET -> {
                        if (hindiStyle) {
                            append("${cap.name} abhi offline hone ki wajah se band hai (NEEDS_INTERNET). ${cap.remediationHint}")
                        } else {
                            append("${cap.name} requires an internet connection (NEEDS_INTERNET). ${cap.remediationHint}")
                        }
                    }
                    CapabilityStatus.SETUP_REQUIRED -> {
                        if (hindiStyle) {
                            append("${cap.name} ke liye setup adhoora hai (SETUP_REQUIRED): ${cap.statusReason} ${cap.remediationHint}")
                        } else {
                            append("${cap.name} status is SETUP_REQUIRED: ${cap.statusReason} ${cap.remediationHint}")
                        }
                    }
                    CapabilityStatus.TEMPORARILY_UNAVAILABLE -> {
                        if (hindiStyle) {
                            append("${cap.name} abhi temporarily unavailable hai: ${cap.statusReason} ${cap.remediationHint}")
                        } else {
                            append("${cap.name} is TEMPORARILY_UNAVAILABLE: ${cap.statusReason} ${cap.remediationHint}")
                        }
                    }
                    CapabilityStatus.NOT_IMPLEMENTED -> {
                        if (hindiStyle) {
                            append("Nahi, ${cap.name} abhi implemented nahi hai (NOT_IMPLEMENTED): ${cap.statusReason}")
                        } else {
                            append("No, ${cap.name} is NOT_IMPLEMENTED: ${cap.statusReason}")
                        }
                    }
                }
            }
            if (!report.isGeminiApiKeyConfigured && targeted.none { it.id == "ai_chat" }) {
                append("\n\nNote: Gemini API Key abhi set nahi hai, isliye yeh live status report device ke Capability Registry se generate hui hai.")
            }
        }.trim()
    }

    private fun formatOverviewAnswer(report: SelfAwarenessReport, hindiStyle: Boolean): String {
        val available = report.availableCapabilities
        val needsPerm = report.needsPermissionCapabilities
        val needsKey = report.needsApiKeyCapabilities
        val needsNet = report.needsInternetCapabilities
        val setupOrPaused = report.setupRequiredCapabilities + report.temporarilyUnavailableCapabilities
        val notImpl = report.notImplementedCapabilities

        return buildString {
            if (hindiStyle) {
                append("Meri live self-awareness report ke hisab se abhi yeh features ka exact status hai:\n")
            } else {
                append("Here is my live capability status right now:\n")
            }

            if (available.isNotEmpty()) {
                append("\n• Available (${available.size}): ")
                append(available.joinToString(", ") { it.name })
            }

            if (needsPerm.isNotEmpty()) {
                append("\n• Needs Permission (${needsPerm.size}): ")
                append(needsPerm.joinToString("; ") { cap ->
                    "${cap.name} [${cap.missingPermissions.joinToString(", ") { it.label }}]"
                })
            }

            if (needsKey.isNotEmpty()) {
                append("\n• Needs API Key (${needsKey.size}): ")
                append(needsKey.joinToString(", ") { "${it.name} (${it.definition.apiKeyName})" })
            }

            if (needsNet.isNotEmpty()) {
                append("\n• Needs Internet (${needsNet.size}): ")
                append(needsNet.joinToString(", ") { it.name })
            }

            if (setupOrPaused.isNotEmpty()) {
                append("\n• Setup / Toggle Required (${setupOrPaused.size}): ")
                append(setupOrPaused.joinToString("; ") { "${it.name} (${it.status.label})" })
            }

            if (notImpl.isNotEmpty()) {
                append("\n• Not Implemented (${notImpl.size}): ")
                append(notImpl.joinToString(", ") { it.name })
            }

            if (hindiStyle) {
                append("\n\nPoori live details dekhne ke liye Settings > Capability Center khol sakte ho.")
            } else {
                append("\n\nOpen Settings > Capability Center anytime to inspect requirements and enable permissions.")
            }
        }.trim()
    }

    companion object {
        @Volatile
        private var INSTANCE: SelfAwarenessEngine? = null

        fun getInstance(context: Context): SelfAwarenessEngine {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: SelfAwarenessEngine(context.applicationContext ?: context).also { INSTANCE = it }
            }
        }

        fun resetInstanceForTesting() {
            INSTANCE = null
        }

        private val OVERVIEW_CAPABILITY_PATTERNS = listOf(
            "what can you do",
            "what are your capabilities",
            "what are your features",
            "what features do you have",
            "show your capabilities",
            "list your capabilities",
            "list features",
            "which features work",
            "what works right now",
            "capability center",
            "capabilities status",
            "tum kya kar sakte ho",
            "tum kya kar sakti ho",
            "aap kya kar sakte ho",
            "aap kya kar sakti ho",
            "tum kya kya kar sakte ho",
            "tum kya kya kar sakti ho",
            "rafel kya kar sakta hai",
            "rafel kya kar sakti hai",
            "rafel ke features",
            "rafel features",
            "kya kya feature hai",
            "kya kya features hai",
            "kya kya kar sakte ho",
            "kaun kaun se feature kaam kar rahe",
            "kaun se features kaam karte hai",
            "तुम क्या कर सकते हो",
            "तुम क्या कर सकती हो",
            "आप क्या कर सकते हो",
            "राफेल के फीचर्स",
            "राफेल क्या कर सकता है",
            "राफेल क्या कर सकती है",
            "क्या क्या फीचर हैं"
        )

        private val ABILITY_QUESTION_PATTERNS = listOf(
            Regex("^(?:can|could|are)\\s+you\\s+(?:use|open|send|run|access|do|handle|control|read|scan|connect|sync|work|make|take)\\b.*"),
            Regex("^(?:do|does)\\s+(?:you|rafel)\\s+(?:have|support|work)\\b.*"),
            Regex("^is\\s+(?:whatsapp|camera|voice|gemini|screen|overlay|sos|browser|composio|offline|cloud).*?(?:working|available|ready|enabled|implemented).*"),
            Regex("^(?:kya|kyon)\\s+(?:tum|aap|rafel)\\s+.*(?:kar\\s+sakte|kar\\s+sakti|chala\\s+sakte|chala\\s+sakti|use\\s+kar\\s+sakte|use\\s+kar\\s+sakti|bhej\\s+sakte|bhej\\s+sakti|dekh\\s+sakte|dekh\\s+sakti|kaam\\s+karta|kaam\\s+karti|supported).*"),
            Regex("^.*\\b(?:available|working|implemented|ready)\\s+(?:hai|hain|kya)\\??$"),
            Regex("^क्या\\s+(?:तुम|आप|राफेल)\\s+.*(?:कर सकते|कर सकती|चला सकते|चला सकती|यूज कर सकते|इस्तेमाल कर सकते).*")
        )

        fun isBroadCapabilityOverviewQuery(query: String): Boolean {
            val clean = normalize(query)
            return OVERVIEW_CAPABILITY_PATTERNS.any { clean.contains(normalize(it)) }
        }

        fun isCapabilityQuery(query: String): Boolean {
            val clean = normalize(query)
            if (clean.isBlank()) return false
            if (clean.contains("whatsapp status check")) return false
            if (isBroadCapabilityOverviewQuery(clean)) return true
            if (ABILITY_QUESTION_PATTERNS.any { it.matches(clean) }) return true
            val asksAboutFeatureStatus = (clean.contains("permission") ||
                clean.contains("kya tum") || clean.contains("can you") ||
                clean.contains("feature") || clean.contains("features") ||
                clean.contains("capabilities") || clean.contains("kaam karta") ||
                clean.contains("chala sakte") || clean.contains("use kar sakte") ||
                clean.contains("status kya") || clean.contains("ka status"))
            val mentionsKnownFeature = listOf(
                "whatsapp", "camera", "screen", "overlay", "sos", "gemini", "voice",
                "reminder", "routine", "macro", "expense", "browser", "whiteboard",
                "composio", "offline", "cloud", "sync", "notification", "call", "sms", "location"
            ).any { clean.contains(it) }
            return asksAboutFeatureStatus && mentionsKnownFeature
        }

        private fun normalize(text: String): String {
            return Normalizer.normalize(text.trim(), Normalizer.Form.NFC)
                .lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9\\u0900-\\u097F\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        private fun containsWordOrPhrase(haystack: String, needle: String): Boolean {
            if (needle.isBlank()) return false
            return (" $haystack ").contains(" $needle ")
        }

        private fun isHindiOrHinglish(query: String): Boolean {
            val q = query.lowercase(Locale.ROOT)
            if (query.any { it in '\u0900'..'\u097F' }) return true
            return listOf(
                "kya", "tum", "aap", "sakte", "sakti", "hai", "hain", "batao",
                "kaam", "chala", "karo", "kar", "ke", "mein", "nahi"
            ).any { (" ${normalize(q)} ").contains(" $it ") }
        }
    }
}
