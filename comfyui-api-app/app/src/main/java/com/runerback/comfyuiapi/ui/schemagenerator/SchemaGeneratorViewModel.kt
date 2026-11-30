package com.runerback.comfyuiapi.ui.schemagenerator

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.runerback.comfyuiapi.data.model.SchemaFieldRole
import com.runerback.comfyuiapi.data.model.SchemaFieldSelection
import com.runerback.comfyuiapi.data.model.SchemaFieldType
import com.runerback.comfyuiapi.data.model.SchemaGeneratorUiState
import com.runerback.comfyuiapi.data.model.Workflow
import com.runerback.comfyuiapi.data.model.detectOptionKind
import com.runerback.comfyuiapi.data.model.detectSchemaFieldRole
import com.runerback.comfyuiapi.data.model.detectSchemaFieldType
import com.runerback.comfyuiapi.data.repository.ComfyRepository
import com.runerback.comfyuiapi.data.repository.LoadResult
import com.runerback.comfyuiapi.domain.buildSchema
import com.runerback.comfyuiapi.domain.extractBounds
import com.runerback.comfyuiapi.domain.extractUploadKind
import com.runerback.comfyuiapi.domain.schemaToSelections
import com.runerback.comfyuiapi.ui.components.LogBuffer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject

@HiltViewModel
class SchemaGeneratorViewModel @Inject constructor(
    private val repository: ComfyRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(SchemaGeneratorUiState())
    val uiState: StateFlow<SchemaGeneratorUiState> = _uiState.asStateFlow()

    fun loadWorkflow(uri: Uri) {
        LogBuffer.add("schemaGenerator.loadWorkflow: $uri")
        viewModelScope.launch {
            val result = repository.loadWorkflow(uri)
            when (result) {
                is LoadResult.Success -> {
                    val workflow = result.value
                    val objectInfoMap = fetchObjectInfoMap(workflow, forceRefresh = false)
                    val selections = buildSelections(workflow, objectInfoMap)
                    _uiState.update {
                        it.copy(
                            workflowName = result.name,
                            workflow = workflow,
                            selections = selections,
                            isEditingCurrentSchema = false,
                            errorMessage = null,
                            exportedUri = null
                        )
                    }
                    LogBuffer.add("schemaGenerator.loadWorkflow: ${selections.size} fields")
                }
                is LoadResult.Error -> {
                    LogBuffer.add("schemaGenerator.loadWorkflow error: ${result.message}")
                    _uiState.update {
                        it.copy(
                            errorMessage = result.message,
                            workflow = null,
                            selections = emptyList(),
                            isEditingCurrentSchema = false
                        )
                    }
                }
            }
        }
    }

    fun toggleSelection(nodeId: String, fieldName: String) {
        updateSelection(nodeId, fieldName) { it.copy(selected = !it.selected) }
    }

    fun updateType(nodeId: String, fieldName: String, type: SchemaFieldType) {
        updateSelection(nodeId, fieldName) { it.copy(type = type) }
    }

    fun updateRole(nodeId: String, fieldName: String, role: SchemaFieldRole) {
        updateSelection(nodeId, fieldName) { it.copy(role = role) }
    }

    fun updateUploadType(nodeId: String, fieldName: String, uploadType: String) {
        updateSelection(nodeId, fieldName) { it.copy(uploadType = uploadType) }
    }

    fun updateMimeType(nodeId: String, fieldName: String, mimeType: String) {
        updateSelection(nodeId, fieldName) { it.copy(mimeType = mimeType) }
    }

    fun updateMin(nodeId: String, fieldName: String, min: Double?) {
        updateSelection(nodeId, fieldName) { it.copy(min = min) }
    }

    fun updateMax(nodeId: String, fieldName: String, max: Double?) {
        updateSelection(nodeId, fieldName) { it.copy(max = max) }
    }

    fun updateOrder(nodeId: String, fieldName: String, order: Int) {
        updateSelection(nodeId, fieldName) { it.copy(order = order) }
    }

    fun updateMultiline(nodeId: String, fieldName: String, multiline: Boolean) {
        updateSelection(nodeId, fieldName) { it.copy(multiline = multiline) }
    }

    fun updateOptionKind(nodeId: String, fieldName: String, optionKind: String) {
        updateSelection(nodeId, fieldName) { it.copy(optionKind = optionKind) }
    }

    fun updatePrecision(nodeId: String, fieldName: String, precision: Int) {
        updateSelection(nodeId, fieldName) { it.copy(precision = precision.coerceIn(0, 2)) }
    }

    fun exportSchema(uri: Uri) {
        val selections = _uiState.value.selections
        LogBuffer.add("schemaGenerator.exportSchema: ${selections.count { it.selected }} selected")
        viewModelScope.launch {
            val schema = buildSchema(selections)
            val result = repository.saveSchema(uri, schema)
            if (result.isSuccess) {
                _uiState.update { it.copy(exportedUri = uri, errorMessage = null) }
                LogBuffer.add("schemaGenerator.exportSchema: saved to $uri")
            } else {
                val msg = result.exceptionOrNull()?.message ?: "Failed to save schema"
                _uiState.update { it.copy(errorMessage = msg) }
                LogBuffer.add("schemaGenerator.exportSchema: $msg")
            }
        }
    }

    fun loadSchemaForEditing(schema: JsonObject, workflow: Workflow, workflowName: String) {
        LogBuffer.add("schemaGenerator.loadSchemaForEditing")
        val selections = schemaToSelections(schema, workflow)
        _uiState.update {
            it.copy(
                workflowName = workflowName,
                workflow = workflow,
                selections = selections,
                isEditingCurrentSchema = true,
                errorMessage = null,
                exportedUri = null
            )
        }
    }

    fun buildEditedSchema(): JsonObject {
        return buildSchema(_uiState.value.selections)
    }

    fun exitEditMode() {
        _uiState.update { it.copy(isEditingCurrentSchema = false) }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun dismissExported() {
        _uiState.update { it.copy(exportedUri = null) }
    }

    private fun updateSelection(
        nodeId: String,
        fieldName: String,
        transform: (SchemaFieldSelection) -> SchemaFieldSelection
    ) {
        _uiState.update { state ->
            state.copy(
                selections = state.selections.map {
                    if (it.nodeId == nodeId && it.fieldName == fieldName) transform(it) else it
                }
            )
        }
    }

    private suspend fun fetchObjectInfoMap(
        workflow: Workflow,
        forceRefresh: Boolean = false
    ): Map<String, JsonObject> {
        val serverUrl = repository.serverUrl.first()
        if (serverUrl.isBlank()) return emptyMap()
        val classTypes = workflow.values.map { it.class_type }.toSet()
        if (classTypes.isEmpty()) return emptyMap()
        val result = repository.fetchObjectInfos(serverUrl, classTypes, forceRefresh)
        return if (result.isSuccess) {
            result.getOrThrow()
        } else {
            LogBuffer.add("schemaGenerator.fetchObjectInfoMap: failed ${result.exceptionOrNull()?.message}")
            emptyMap()
        }
    }

    fun refreshObjectInfo() {
        val workflow = _uiState.value.workflow ?: return
        viewModelScope.launch {
            val objectInfoMap = fetchObjectInfoMap(workflow, forceRefresh = true)
            val selections = buildSelections(workflow, objectInfoMap)
            _uiState.update {
                it.copy(
                    selections = selections,
                    errorMessage = null
                )
            }
            LogBuffer.add("schemaGenerator.refreshObjectInfo: ${selections.size} fields")
        }
    }

    private fun buildSelections(
        workflow: Workflow,
        objectInfoMap: Map<String, JsonObject> = emptyMap()
    ): List<SchemaFieldSelection> {
        var order = 0
        val selections = mutableListOf<SchemaFieldSelection>()
        for ((nodeId, node) in workflow) {
            val nodeLabel = node._meta?.title?.takeIf { it.isNotBlank() } ?: node.class_type
            val objectInfo = objectInfoMap[node.class_type]
            for ((fieldName, value) in node.inputs) {
                if (value !is JsonPrimitive) continue
                val type = detectSchemaFieldType(value)
                val optionKind = detectOptionKind(fieldName)
                var role = if (optionKind.isNotBlank()) SchemaFieldRole.Option else detectSchemaFieldRole(fieldName, value)
                val uploadKind = if (role == SchemaFieldRole.None) {
                    objectInfo?.let { extractUploadKind(it, node.class_type, fieldName) }
                } else {
                    null
                }
                if (uploadKind != null) role = SchemaFieldRole.Upload
                val bounds = objectInfo?.let { extractBounds(it, node.class_type, fieldName) }
                selections.add(
                    SchemaFieldSelection(
                        nodeId = nodeId,
                        nodeLabel = nodeLabel,
                        fieldName = fieldName,
                        currentValue = value,
                        selected = false,
                        type = type,
                        role = role,
                        mimeType = uploadKind?.let { "$it/*" } ?: "*/*",
                        optionKind = optionKind,
                        order = order++,
                        min = bounds?.first,
                        max = bounds?.second
                    )
                )
            }
        }
        return selections.sortedWith(compareBy({ it.nodeId }, { it.fieldName }))
    }
}
