package inc.`fun`.joyride.skydive.jarvis

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit state machine for multi-step JARVIS task execution, verification, retry, and cancellation. */
internal class AgentStateMachine(
    private val onTransition: (Snapshot) -> Unit = {}
) {
    enum class State(val label: String) {
        IDLE("Listening"),
        UNDERSTANDING("Understanding"),
        PLANNING("Planning"),
        WAITING_FOR_PERMISSION("Needs permission"),
        EXECUTING("Executing"),
        VERIFYING("Verifying"),
        RETRYING("Retrying"),
        WAITING_FOR_USER("Waiting for you"),
        COMPLETED("Completed"),
        FAILED("Failed"),
        CANCELLED("Cancelled")
    }

    data class Snapshot(
        val taskId: String?,
        val goal: String,
        val state: State,
        val stepIndex: Int,
        val totalSteps: Int,
        val detail: String,
        val updatedAtMs: Long
    )

    data class TaskRecord(
        val taskId: String,
        val goal: String,
        val finalState: State,
        val completedSteps: Int,
        val totalSteps: Int,
        val summary: String,
        val timestamp: String
    )

    private val lock = Any()
    private val cancelFlag = AtomicBoolean(false)
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val history = ArrayDeque<TaskRecord>(40)
    private val intermediates = LinkedHashMap<String, String>()

    @Volatile var state: State = State.IDLE
        private set
    @Volatile var activeTaskId: String? = null
        private set
    @Volatile var activeGoal: String = ""
        private set
    @Volatile var currentStep: Int = 0
        private set
    @Volatile var totalSteps: Int = 0
        private set
    @Volatile var lastDetail: String = ""
        private set

    fun isCancelled(): Boolean = cancelFlag.get()

    fun beginTask(goal: String, steps: Int = 1): String {
        val id = UUID.randomUUID().toString().take(8)
        cancelFlag.set(false)
        synchronized(lock) {
            activeTaskId = id
            activeGoal = goal.take(160)
            currentStep = 0
            totalSteps = steps.coerceAtLeast(1)
            intermediates.clear()
        }
        transition(State.PLANNING, goal.take(60))
        return id
    }

    fun transition(next: State, detail: String = "", stepIndex: Int = currentStep, total: Int = totalSteps) {
        val snap = synchronized(lock) {
            state = next
            currentStep = stepIndex
            totalSteps = total.coerceAtLeast(0)
            lastDetail = detail.take(120)
            Snapshot(
                taskId = activeTaskId,
                goal = activeGoal,
                state = next,
                stepIndex = currentStep,
                totalSteps = totalSteps,
                detail = lastDetail,
                updatedAtMs = System.currentTimeMillis()
            )
        }
        onTransition(snap)
    }

    fun saveIntermediate(key: String, value: String) {
        synchronized(lock) {
            if (intermediates.size >= 32) {
                intermediates.remove(intermediates.keys.first())
            }
            intermediates[key] = value.take(240)
        }
    }

    fun getIntermediate(key: String): String? = synchronized(lock) { intermediates[key] }

    fun cancelActive(reason: String = "Cancelled by user"): Boolean {
        val hadTask = activeTaskId != null && state != State.IDLE &&
            state != State.COMPLETED && state != State.FAILED && state != State.CANCELLED
        cancelFlag.set(true)
        if (hadTask) {
            finishTask(State.CANCELLED, currentStep, reason)
        }
        return hadTask
    }

    fun finishTask(finalState: State, completedSteps: Int, summary: String) {
        val record = synchronized(lock) {
            val id = activeTaskId ?: UUID.randomUUID().toString().take(8)
            val rec = TaskRecord(
                taskId = id,
                goal = activeGoal.ifBlank { summary.take(60) },
                finalState = finalState,
                completedSteps = completedSteps,
                totalSteps = totalSteps,
                summary = summary.take(200),
                timestamp = fmt.format(Date())
            )
            if (history.size >= 40) history.removeFirst()
            history.addLast(rec)
            state = finalState
            lastDetail = summary.take(120)
            rec
        }
        onTransition(
            Snapshot(
                taskId = record.taskId,
                goal = record.goal,
                state = finalState,
                stepIndex = completedSteps,
                totalSteps = record.totalSteps,
                detail = record.summary,
                updatedAtMs = System.currentTimeMillis()
            )
        )
    }

    fun resetToIdle() {
        cancelFlag.set(false)
        synchronized(lock) {
            activeTaskId = null
            activeGoal = ""
            currentStep = 0
            totalSteps = 0
            lastDetail = ""
            intermediates.clear()
        }
        transition(State.IDLE, "Listening")
    }

    fun recentHistory(limit: Int = 10): List<TaskRecord> = synchronized(lock) {
        history.toList().takeLast(limit.coerceIn(1, 40)).reversed()
    }
}
