package page.sharath.aato

import android.app.Application
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import page.sharath.aato.core.AgentSession
import page.sharath.aato.core.AsrClient
import page.sharath.aato.core.MemoryStore
import page.sharath.aato.core.PolicyGuard
import page.sharath.aato.core.ProviderClient
import page.sharath.aato.core.RoutineStore
import page.sharath.aato.data.AatoPrefs
import page.sharath.aato.data.ChatStore
import page.sharath.aato.data.NotificationLedger
import page.sharath.aato.service.AatoControlManager
import page.sharath.aato.service.LocalAsrModelManager
import page.sharath.aato.service.LocalSherpaAsrEngine
import page.sharath.aato.service.RoutineScheduler
import java.io.File

class AatoApp : Application() {
    lateinit var prefs: AatoPrefs
        private set
    lateinit var policy: PolicyGuard
        private set
    lateinit var memory: MemoryStore
        private set
    lateinit var ledger: NotificationLedger
        private set
    lateinit var routines: RoutineStore
        private set
    lateinit var chats: ChatStore
        private set
    lateinit var providerClient: ProviderClient
        private set
    lateinit var asrClient: AsrClient
        private set
    lateinit var localAsrModels: LocalAsrModelManager
        private set
    lateinit var localAsrEngine: LocalSherpaAsrEngine
        private set

    data class LiveRunState(
        val running: Boolean = false,
        val runningChatId: String? = null,
        val status: String = "",
        val step: Int = 0,
        val maxSteps: Int = 0,
        val lastCommand: String = "",
        val recentCommands: List<String> = emptyList(),
        val pendingAskId: String? = null,
        val streamingText: String = "",
        val thinkingText: String = "",
        val plan: AgentSession.PlanState? = null,
        val liveTokens: Int = 0,
        val liveCostUsd: Double = 0.0,
        val startedAtMs: Long = 0L,
        val latestArtifactPath: String? = null,
    )

    data class PendingPrompt(
        val chatId: String,
        val prompt: String,
        val imageBase64: String? = null,
        val imageMime: String = "image/jpeg",
        val approveNextAction: Boolean = false,
        val queuedAtMs: Long = System.currentTimeMillis(),
    )

    private val _liveState = MutableStateFlow(LiveRunState())
    val liveState: StateFlow<LiveRunState> = _liveState.asStateFlow()

    private val _pendingPrompt = MutableStateFlow<PendingPrompt?>(null)
    val pendingPrompt: StateFlow<PendingPrompt?> = _pendingPrompt.asStateFlow()

    fun updateLiveState(transform: (LiveRunState) -> LiveRunState) {
        _liveState.value = transform(_liveState.value)
    }

    fun queuePendingPrompt(pending: PendingPrompt) {
        _pendingPrompt.value = pending
    }

    fun clearPendingPrompt() {
        _pendingPrompt.value = null
    }

    /** Atomically pops the queued prompt if it was queued within the last 5 minutes. */
    fun consumePendingPrompt(maxAgeMs: Long = 5 * 60_000L): PendingPrompt? {
        val current = _pendingPrompt.value ?: return null
        _pendingPrompt.value = null
        val age = System.currentTimeMillis() - current.queuedAtMs
        return if (age in 0L..maxAgeMs) current else null
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = AatoPrefs(this)
        policy = PolicyGuard()
        val memDir = File(filesDir, "memory")
        memory = MemoryStore(memDir.toPath())
        ledger = NotificationLedger(File(memDir, "ledger/notifications.jsonl"), policy)
        routines = RoutineStore(File(memDir, "routines.json"))
        chats = ChatStore(filesDir)
        providerClient = ProviderClient()
        asrClient = AsrClient()
        localAsrModels = LocalAsrModelManager(this)
        localAsrEngine = LocalSherpaAsrEngine(localAsrModels)
        if (prefs.asrEngine == AsrClient.ENGINE_LOCAL_SHERPA && localAsrModels.isInstalled(prefs.asrLocalModelId)) {
            localAsrEngine.warmUpAsync(prefs.asrLocalModelId)
        }
        runCatching { RoutineScheduler.sync(this) }
        runCatching { AatoControlManager.syncNotificationListenerBinding(this) }
        Thread {
            runCatching { AatoControlManager.syncOnDemandIdleState(this) }
        }.start()
    }

    companion object {
        lateinit var instance: AatoApp
            private set
    }
}
