package com.runerback.comfyuiapi.service

import android.content.Context
import android.content.Intent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.core.content.ContextCompat
import com.runerback.comfyuiapi.data.datasource.ComfyEvent
import com.runerback.comfyuiapi.data.model.GeneratedOutput
import com.runerback.comfyuiapi.data.model.GenerationStatus
import com.runerback.comfyuiapi.data.model.ParameterKey
import com.runerback.comfyuiapi.data.model.QueueState
import com.runerback.comfyuiapi.data.model.TaskItem
import com.runerback.comfyuiapi.data.model.TaskStatus
import com.runerback.comfyuiapi.data.model.Workflow
import com.runerback.comfyuiapi.data.repository.ComfyRepository
import com.runerback.comfyuiapi.ui.components.LogBuffer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GenerationCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: ComfyRepository
) {

    private val _queueState = MutableStateFlow(QueueState())
    val queueState: StateFlow<QueueState> = _queueState.asStateFlow()

    private val _generationStatus = MutableStateFlow<GenerationStatus>(GenerationStatus.Idle)
    val generationStatus: StateFlow<GenerationStatus> = _generationStatus.asStateFlow()

    private val _outputs = MutableStateFlow<List<GeneratedOutput>>(emptyList())
    val outputs: StateFlow<List<GeneratedOutput>> = _outputs.asStateFlow()

    private val _preview = MutableStateFlow<ImageBitmap?>(null)
    val preview: StateFlow<ImageBitmap?> = _preview.asStateFlow()

    private var serviceScope: CoroutineScope? = null
    private var runnerJob: Job? = null
    private var currentTaskJob: Job? = null
    private var listenerJob: Job? = null
    private var listenerUrl: String = ""

    private var currentServerUrl: String = ""
    private var currentWorkflow: Workflow? = null

    private var activePromptId: String? = null
    private var activeTaskId: String? = null
    private var activeTaskIndex: Int = 0
    private var lastNode: String? = null
    private var lastProgress: Pair<Int, Int>? = null
    private val terminalSignals = mutableMapOf<String, CompletableDeferred<Result<Unit>>>()

    fun attachService(scope: CoroutineScope) {
        serviceScope = scope
        ensureListener()
        ensureRunner()
    }

    fun detachService() {
        serviceScope = null
        runnerJob?.cancel()
        runnerJob = null
        currentTaskJob = null
        listenerJob?.cancel()
        listenerJob = null
    }

    suspend fun enqueue(serverUrl: String, workflow: Workflow, snapshots: List<Map<ParameterKey, JsonElement>>) {
        currentServerUrl = serverUrl
        currentWorkflow = workflow

        _queueState.update { state ->
            val startIndex = state.nextIndex
            val newItems = snapshots.mapIndexed { offset, snapshot ->
                TaskItem(
                    id = UUID.randomUUID().toString(),
                    index = startIndex + offset,
                    valuesSnapshot = snapshot
                )
            }
            state.copy(
                items = state.items + newItems,
                nextIndex = startIndex + snapshots.size
            )
        }

        LogBuffer.add("coordinator.enqueue: ${snapshots.size} tasks, queue size=${_queueState.value.items.size}")
        startService()
        ensureListener()
        ensureRunner()
    }

    fun cancelCurrent() {
        LogBuffer.add("coordinator.cancelCurrent")
        currentTaskJob?.cancel()
        val url = currentServerUrl
        serviceScope?.launch {
            if (url.isNotBlank()) {
                repository.cancelGeneration(url)
            }
        }
    }

    fun cancelAll() {
        LogBuffer.add("coordinator.cancelAll")
        runnerJob?.cancel()
        runnerJob = null
        currentTaskJob?.cancel()
        currentTaskJob = null
        failAllSignals(CancellationException("Cancelled"))
        val url = currentServerUrl
        serviceScope?.launch {
            if (url.isNotBlank()) {
                repository.cancelGeneration(url)
            }
        }
        _queueState.update { QueueState() }
        _generationStatus.update { GenerationStatus.Cancelled }
        _preview.update { null }
    }

    fun cancelQueued(ids: List<String>) {
        if (ids.isEmpty()) return
        LogBuffer.add("coordinator.cancelQueued: ${ids.size} tasks")
        _queueState.update { state ->
            state.copy(items = state.items.filterNot { it.id in ids && it.status == TaskStatus.Queued })
        }
    }

    fun cancelAllQueued() {
        LogBuffer.add("coordinator.cancelAllQueued")
        _queueState.update { state ->
            state.copy(items = state.items.filter { it.status != TaskStatus.Queued })
        }
    }

    fun clearQueue() {
        LogBuffer.add("coordinator.clearQueue")
        runnerJob?.cancel()
        runnerJob = null
        currentTaskJob?.cancel()
        currentTaskJob = null
        failAllSignals(CancellationException("Queue cleared"))
        _queueState.update { QueueState() }
        _generationStatus.update { GenerationStatus.Idle }
        _preview.update { null }
    }

    private fun startService() {
        val intent = Intent(context, ComfyGenerationService::class.java).apply {
            action = ComfyGenerationService.ACTION_START
        }
        ContextCompat.startForegroundService(context, intent)
    }

    private fun ensureRunner() {
        val scope = serviceScope ?: return
        if (runnerJob?.isActive == true) return

        runnerJob = scope.launch {
            while (isActive) {
                val next = _queueState.value.items.firstOrNull { it.status == TaskStatus.Queued }
                if (next == null) {
                    _generationStatus.update { GenerationStatus.Idle }
                    break
                }
                runTask(next)
            }
            runnerJob = null
        }
    }

    private fun ensureListener() {
        val scope = serviceScope ?: return
        if (listenerJob?.isActive == true && listenerUrl == currentServerUrl) return
        listenerJob?.cancel()
        if (currentServerUrl.isBlank()) return
        listenerUrl = currentServerUrl
        LogBuffer.add("coordinator.ensureListener: starting persistent listener for $listenerUrl")
        listenerJob = scope.launch {
            repository.observeEvents(listenerUrl).collect { event ->
                handleEvent(listenerUrl, event)
            }
        }
    }

    private fun handleEvent(serverUrl: String, event: ComfyEvent) {
        when (event) {
            is ComfyEvent.Connected -> {
                LogBuffer.add("coordinator.handleEvent: websocket connected")
            }
            is ComfyEvent.Executing -> {
                if (event.promptId == activePromptId && event.promptId != null) {
                    lastNode = event.nodeId
                    updateRunningStatus()
                }
            }
            is ComfyEvent.Progress -> {
                if (event.promptId == activePromptId && event.promptId != null) {
                    lastProgress = event.value to event.max
                    updateRunningStatus()
                    val taskId = activeTaskId
                    if (taskId != null) {
                        updateQueueItem(taskId) { it.copy(progress = lastProgress) }
                    }
                }
            }
            is ComfyEvent.Preview -> {
                _preview.update { event.bitmap }
            }
            is ComfyEvent.Executed -> {
                val scope = serviceScope ?: return
                scope.launch {
                    val outputs = repository.fetchOutputsFromNodeOutput(serverUrl, event.output)
                    appendOutputs(outputs)
                }
            }
            is ComfyEvent.Success -> {
                val promptId = event.promptId ?: return
                LogBuffer.add("coordinator.handleEvent: success promptId=$promptId")
                terminalSignals.remove(promptId)?.complete(Result.success(Unit))
                val scope = serviceScope ?: return
                scope.launch {
                    // backstop: pick up anything the executed events missed
                    val outputs = repository.fetchOutputs(serverUrl, promptId)
                    appendOutputs(outputs)
                }
            }
            is ComfyEvent.Error -> {
                LogBuffer.add("coordinator.handleEvent: error ${event.message} promptId=${event.promptId}")
                val promptId = event.promptId
                if (promptId != null) {
                    terminalSignals.remove(promptId)?.complete(Result.failure(Exception(event.message)))
                }
                if (promptId == activePromptId || promptId == null) {
                    _generationStatus.update { GenerationStatus.Error(event.message) }
                }
            }
            is ComfyEvent.Interrupted -> {
                val promptId = event.promptId ?: return
                LogBuffer.add("coordinator.handleEvent: interrupted promptId=$promptId")
                terminalSignals.remove(promptId)?.complete(Result.failure(Exception("Interrupted")))
            }
        }
    }

    private fun updateRunningStatus() {
        _generationStatus.update {
            GenerationStatus.Running(
                currentNode = lastNode,
                progress = lastProgress,
                currentQueueIndex = activeTaskIndex,
                queueSize = _queueState.value.items.size
            )
        }
    }

    private fun appendOutputs(newOutputs: List<GeneratedOutput>) {
        if (newOutputs.isEmpty()) return
        _outputs.update { existing ->
            val existingNames = existing.map { it.filename }.toSet()
            existing + newOutputs.filter { it.filename !in existingNames }
        }
    }

    private fun failAllSignals(cause: Throwable) {
        terminalSignals.values.forEach { it.complete(Result.failure(cause)) }
        terminalSignals.clear()
    }

    private suspend fun runTask(task: TaskItem) {
        val scope = serviceScope ?: return
        val workflow = currentWorkflow ?: return
        val serverUrl = currentServerUrl
        val patched = repository.patchWorkflow(workflow, task.valuesSnapshot)
        val promptId = UUID.randomUUID().toString()
        val timeoutMs = repository.generationTimeoutMs.first()
        LogBuffer.add("coordinator.runTask: starting task #${task.index} promptId=$promptId timeoutMs=$timeoutMs")

        val signal = CompletableDeferred<Result<Unit>>()
        terminalSignals[promptId] = signal
        activePromptId = promptId
        activeTaskId = task.id
        activeTaskIndex = task.index
        lastNode = null
        lastProgress = null

        val queueResult = repository.queue(serverUrl, patched, promptId)
        if (queueResult.isFailure) {
            terminalSignals.remove(promptId)
            clearActive()
            val msg = queueResult.exceptionOrNull()?.message ?: "Failed to queue prompt"
            LogBuffer.add("coordinator.runTask: queue failed: $msg")
            updateQueueItem(task.id) { it.copy(status = TaskStatus.Failed(msg)) }
            return
        }

        _generationStatus.update { GenerationStatus.Connecting }
        updateQueueItem(task.id) { it.copy(status = TaskStatus.Running) }

        val waitJob = scope.launch {
            try {
                withTimeout(timeoutMs) { signal.await() }
            } catch (_: TimeoutCancellationException) {
                signal.complete(Result.failure(Exception("Timed out waiting for ComfyUI to finish. Check server logs.")))
            } catch (_: CancellationException) {
                signal.complete(Result.failure(CancellationException("Cancelled")))
            }
        }
        currentTaskJob = waitJob
        val result = signal.await()
        currentTaskJob = null

        val timedOut = result.exceptionOrNull()?.message?.startsWith("Timed out") == true
        val cancelled = result.exceptionOrNull() is CancellationException
        val finalStatus = when {
            waitJob.isCancelled || cancelled -> TaskStatus.Cancelled
            result.isSuccess -> {
                _generationStatus.update { GenerationStatus.Completed(promptId) }
                TaskStatus.Completed
            }
            timedOut -> {
                val outputs = repository.fetchOutputs(serverUrl, promptId)
                if (outputs.isNotEmpty()) {
                    LogBuffer.add("coordinator.runTask: timeout but found ${outputs.size} outputs in history")
                    appendOutputs(outputs)
                    _generationStatus.update { GenerationStatus.Completed(promptId) }
                    TaskStatus.Completed
                } else {
                    TaskStatus.Failed(result.exceptionOrNull()?.message ?: "Timed out")
                }
            }
            else -> TaskStatus.Failed(result.exceptionOrNull()?.message ?: "Task ended unexpectedly")
        }

        clearActive()
        updateQueueItem(task.id) { it.copy(status = finalStatus, progress = null) }
        LogBuffer.add("coordinator.runTask: task #${task.index} finished with status=$finalStatus")
    }

    private fun clearActive() {
        activePromptId = null
        activeTaskId = null
        lastNode = null
        lastProgress = null
    }

    private fun updateQueueItem(id: String, transform: (TaskItem) -> TaskItem) {
        _queueState.update { state ->
            val newItems = state.items.map { item ->
                if (item.id == id) transform(item) else item
            }
            state.copy(items = newItems)
        }
    }
}
