package page.sharath.aato

import android.app.Application
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import page.sharath.aato.core.AgentSession
import page.sharath.aato.core.MemoryStore
import page.sharath.aato.core.PolicyGuard
import page.sharath.aato.core.ProviderClient
import page.sharath.aato.core.RoutineStore
import page.sharath.aato.data.AatoPrefs
import page.sharath.aato.data.ChatStore
import page.sharath.aato.data.NotificationLedger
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

    private val _liveState = MutableStateFlow(LiveRunState())
    val liveState: StateFlow<LiveRunState> = _liveState.asStateFlow()

    fun updateLiveState(transform: (LiveRunState) -> LiveRunState) {
        _liveState.value = transform(_liveState.value)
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
        runCatching { RoutineScheduler.sync(this) }
    }

    companion object {
        lateinit var instance: AatoApp
            private set
    }
}
