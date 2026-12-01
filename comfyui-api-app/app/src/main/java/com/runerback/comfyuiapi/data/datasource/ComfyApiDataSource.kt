package com.runerback.comfyuiapi.data.datasource

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.runerback.comfyuiapi.data.model.OutputKind
import com.runerback.comfyuiapi.data.model.OutputRef
import com.runerback.comfyuiapi.data.model.PromptRequest
import com.runerback.comfyuiapi.data.model.WsMessage
import com.runerback.comfyuiapi.data.model.Workflow
import com.runerback.comfyuiapi.ui.components.LogBuffer
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton

sealed class ComfyEvent {
    data object Connected : ComfyEvent()
    data class Executing(val nodeId: String?, val promptId: String?) : ComfyEvent()
    data class Progress(val value: Int, val max: Int, val promptId: String?) : ComfyEvent()
    data class Preview(val bitmap: ImageBitmap) : ComfyEvent()
    data class Executed(val nodeId: String, val output: JsonObject, val promptId: String?) : ComfyEvent()
    data class Success(val promptId: String?) : ComfyEvent()
    data class Error(val message: String, val promptId: String? = null) : ComfyEvent()
    data class Interrupted(val promptId: String?) : ComfyEvent()
}

@Singleton
class ComfyApiDataSource @Inject constructor(
    private val client: HttpClient,
    private val json: kotlinx.serialization.json.Json
) {

    suspend fun queuePrompt(serverUrl: String, workflow: Workflow, clientId: String, promptId: String): Result<Unit> {
        LogBuffer.add("api.queuePrompt: $serverUrl/prompt promptId=$promptId")
        return try {
            val response: HttpResponse = client.post("$serverUrl/prompt") {
                contentType(ContentType.Application.Json)
                setBody(PromptRequest(workflow, clientId, promptId))
            }
            val bodyText = response.bodyAsText()
            LogBuffer.add("api.queuePrompt: status=${response.status} body=$bodyText")
            if (response.status == HttpStatusCode.OK) {
                Result.success(Unit)
            } else {
                Result.failure(Exception("HTTP ${response.status}: $bodyText"))
            }
        } catch (e: Exception) {
            LogBuffer.add("api.queuePrompt: exception ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun interrupt(serverUrl: String): Result<Unit> {
        LogBuffer.add("api.interrupt: $serverUrl/interrupt")
        return try {
            val response: HttpResponse = client.post("$serverUrl/interrupt")
            val bodyText = response.bodyAsText()
            LogBuffer.add("api.interrupt: status=${response.status} body=$bodyText")
            if (response.status == HttpStatusCode.OK) {
                Result.success(Unit)
            } else {
                Result.failure(Exception("HTTP ${response.status}: $bodyText"))
            }
        } catch (e: Exception) {
            LogBuffer.add("api.interrupt: exception ${e.message}")
            Result.failure(e)
        }
    }

    fun observe(serverUrl: String, clientId: String): Flow<ComfyEvent> = flow {
        val wsUrl = serverUrlToWsUrl(serverUrl)
        LogBuffer.add("api.observe: wsUrl=$wsUrl")
        while (true) {
            try {
                client.webSocket("$wsUrl/ws?clientId=$clientId") {
                    LogBuffer.add("api.observe: websocket connected")
                    emit(ComfyEvent.Connected)

                    for (frame in incoming) {
                        when (frame) {
                            is Frame.Text -> {
                                val raw = frame.data.decodeToString()
                                LogBuffer.add("api.observe: text frame $raw")
                                val message = parseWsMessage(frame.data)
                                val event = messageToEvent(message)
                                if (event != null) {
                                    emit(event)
                                } else {
                                    LogBuffer.add("api.observe: ignored type=${message.type} prompt_id=${message.data?.get("prompt_id")?.jsonPrimitive?.content}")
                                }
                            }
                            is Frame.Binary -> {
                                val bytes = frame.readBytes()
                                LogBuffer.add("api.observe: binary frame ${bytes.size} bytes")
                                decodePreview(bytes)?.let { emit(ComfyEvent.Preview(it)) }
                            }
                            else -> Unit
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogBuffer.add("api.observe: exception ${e.message}")
            }
            LogBuffer.add("api.observe: connection closed, reconnecting")
            kotlinx.coroutines.delay(2000)
        }
    }

    suspend fun fetchHistory(serverUrl: String, promptId: String): Result<JsonObject> {
        LogBuffer.add("api.fetchHistory: $serverUrl/history/$promptId")
        return try {
            val response: HttpResponse = client.get("$serverUrl/history/$promptId")
            val bodyText = response.bodyAsText()
            LogBuffer.add("api.fetchHistory: status=${response.status} body=$bodyText")
            if (response.status == HttpStatusCode.OK) {
                Result.success(json.decodeFromString(bodyText))
            } else {
                Result.failure(Exception("HTTP ${response.status}: $bodyText"))
            }
        } catch (e: Exception) {
            LogBuffer.add("api.fetchHistory: exception ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun fetchObjectInfo(serverUrl: String, nodeClass: String): Result<JsonObject> {
        LogBuffer.add("api.fetchObjectInfo: $serverUrl/object_info/$nodeClass")
        return try {
            val response: HttpResponse = client.get("$serverUrl/object_info/$nodeClass")
            val bodyText = response.bodyAsText()
            LogBuffer.add("api.fetchObjectInfo: status=${response.status}")
            if (response.status == HttpStatusCode.OK) {
                Result.success(json.decodeFromString(bodyText))
            } else {
                Result.failure(Exception("HTTP ${response.status}: $bodyText"))
            }
        } catch (e: Exception) {
            LogBuffer.add("api.fetchObjectInfo: exception ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun fetchImage(serverUrl: String, ref: OutputRef): Result<ImageBitmap> {
        LogBuffer.add("api.fetchImage: $serverUrl/view filename=${ref.filename}")
        val bytesResult = fetchOutputFile(serverUrl, ref)
        val bytes = bytesResult.getOrNull()
            ?: return Result.failure(bytesResult.exceptionOrNull() ?: Exception("Failed to fetch image"))
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        return if (bitmap == null) {
            LogBuffer.add("api.fetchImage: decode failed for ${ref.filename}")
            Result.failure(Exception("Failed to decode image"))
        } else {
            LogBuffer.add("api.fetchImage: decoded ${bitmap.width}x${bitmap.height}")
            Result.success(bitmap.asImageBitmap())
        }
    }

    suspend fun fetchOutputFile(serverUrl: String, ref: OutputRef): Result<ByteArray> {
        LogBuffer.add("api.fetchOutputFile: $serverUrl/view filename=${ref.filename}")
        return try {
            val bytes = client.get("$serverUrl/view") {
                parameter("filename", ref.filename)
                parameter("subfolder", ref.subfolder)
                parameter("type", ref.type)
            }.body<ByteArray>()
            LogBuffer.add("api.fetchOutputFile: ${bytes.size} bytes")
            Result.success(bytes)
        } catch (e: Exception) {
            LogBuffer.add("api.fetchOutputFile: exception ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun uploadFile(
        serverUrl: String,
        filename: String,
        bytes: ByteArray,
        uploadType: String
    ): Result<String> {
        LogBuffer.add("api.uploadFile: $serverUrl/upload/image filename=$filename bytes=${bytes.size}")
        return try {
            val response: HttpResponse = client.post("$serverUrl/upload/image") {
                setBody(
                    MultiPartFormDataContent(
                        formData {
                            append("type", uploadType)
                            append("subfolder", "")
                            append("image", bytes, Headers.build {
                                append(HttpHeaders.ContentDisposition, "filename=\"$filename\"")
                                append(HttpHeaders.ContentType, guessMimeType(filename))
                            })
                        }
                    )
                )
            }
            if (response.status == HttpStatusCode.OK) {
                val body: JsonObject = response.body()
                val name = body["name"]?.jsonPrimitive?.content
                LogBuffer.add("api.uploadFile: response name=$name")
                if (name != null) {
                    Result.success(name)
                } else {
                    Result.failure(Exception("No filename in upload response"))
                }
            } else {
                LogBuffer.add("api.uploadFile: status=${response.status}")
                Result.failure(Exception("HTTP ${response.status}"))
            }
        } catch (e: Exception) {
            LogBuffer.add("api.uploadFile: exception ${e.message}")
            Result.failure(e)
        }
    }

    private fun guessMimeType(filename: String): String {
        return when (filename.substringAfterLast(".", "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "avi" -> "video/x-msvideo"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            "ogg" -> "audio/ogg"
            else -> "application/octet-stream"
        }
    }

    private fun serverUrlToWsUrl(serverUrl: String): String {
        return when {
            serverUrl.startsWith("http://", ignoreCase = true) ->
                "ws://" + serverUrl.substringAfter("http://")
            serverUrl.startsWith("https://", ignoreCase = true) ->
                "wss://" + serverUrl.substringAfter("https://")
            else -> "ws://$serverUrl"
        }
    }

    private fun parseWsMessage(data: ByteArray): WsMessage {
        val text = data.decodeToString()
        return json.decodeFromString(WsMessage.serializer(), text)
    }

    private fun messageToEvent(message: WsMessage): ComfyEvent? {
        val data = message.data ?: return null
        val promptId = data["prompt_id"]?.jsonPrimitive?.contentOrNull

        return when (message.type) {
            "execution_start" -> ComfyEvent.Executing(null, promptId)
            "executing" -> {
                val node = data["node"]?.jsonPrimitive?.contentOrNull
                if (node == null) null else ComfyEvent.Executing(node, promptId)
            }
            "progress" -> {
                val value = data["value"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
                val max = data["max"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
                ComfyEvent.Progress(value, max, promptId)
            }
            "executed" -> {
                val node = data["node"]?.jsonPrimitive?.contentOrNull ?: return null
                val output = data["output"]?.jsonObject ?: return null
                ComfyEvent.Executed(node, output, promptId)
            }
            "execution_success" -> ComfyEvent.Success(promptId)
            "execution_error" -> {
                val msg = data["exception_message"]?.jsonPrimitive?.contentOrNull ?: "Unknown error"
                ComfyEvent.Error(msg, promptId)
            }
            "execution_interrupted" -> ComfyEvent.Interrupted(promptId)
            else -> null
        }
    }

    private fun decodePreview(bytes: ByteArray): ImageBitmap? {
        if (bytes.size < 8) {
            LogBuffer.add("api.decodePreview: too small ${bytes.size}")
            return null
        }
        val type = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        val format = ByteBuffer.wrap(bytes, 4, 4).order(ByteOrder.BIG_ENDIAN).int
        LogBuffer.add("api.decodePreview: type=$type format=$format size=${bytes.size}")
        if (type != 1) return null
        val imageBytes = bytes.copyOfRange(8, bytes.size)
        val bitmap = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
        if (bitmap == null) {
            LogBuffer.add("api.decodePreview: BitmapFactory.decodeByteArray returned null")
            return null
        }
        LogBuffer.add("api.decodePreview: decoded ${bitmap.width}x${bitmap.height}")
        return bitmap.asImageBitmap()
    }
}

private val VIDEO_EXTENSIONS = setOf("mp4", "webm", "mov", "mkv", "avi", "m4v")

fun isVideoFilename(name: String): Boolean {
    return name.substringAfterLast(".", "").lowercase() in VIDEO_EXTENSIONS
}

fun JsonObject.collectOutputRefs(nodeId: String): List<OutputRef> {
    val outputs = this[nodeId]?.jsonObject?.get("outputs")?.jsonObject ?: return emptyList()
    val refs = mutableListOf<OutputRef>()
    for ((_, outputValue) in outputs) {
        val outputObj = outputValue as? kotlinx.serialization.json.JsonObject ?: continue
        refs.addAll(outputObj.collectNodeOutputRefs())
    }
    LogBuffer.add("api.collectOutputRefs: $nodeId -> ${refs.size} refs")
    return refs
}

fun JsonObject.collectNodeOutputRefs(): List<OutputRef> {
    val refs = mutableListOf<OutputRef>()

    val images = this["images"]?.jsonArray
    images?.forEach { image ->
        val obj = image as? kotlinx.serialization.json.JsonObject ?: return@forEach
        val filename = obj["filename"]?.jsonPrimitive?.content ?: return@forEach
        refs.add(
            OutputRef(
                filename = filename,
                subfolder = obj["subfolder"]?.jsonPrimitive?.content ?: "",
                type = obj["type"]?.jsonPrimitive?.content ?: "output",
                // core SaveVideo/SaveWEBM report videos under the "images" key
                kind = if (isVideoFilename(filename)) OutputKind.Video else OutputKind.Image
            )
        )
    }

    val audio = this["audio"]?.jsonArray
    audio?.forEach { item ->
        val obj = item as? kotlinx.serialization.json.JsonObject ?: return@forEach
        refs.add(
            OutputRef(
                filename = obj["filename"]?.jsonPrimitive?.content ?: return@forEach,
                subfolder = obj["subfolder"]?.jsonPrimitive?.content ?: "",
                type = obj["type"]?.jsonPrimitive?.content ?: "output",
                kind = OutputKind.Audio
            )
        )
    }

    // VideoHelperSuite nodes (VHS_VideoCombine, VHS_LoadVideo) emit "gifs" entries
    // with a "format" field like "video/h264-mp4" or "image/gif"
    val gifs = this["gifs"]?.jsonArray
    gifs?.forEach { item ->
        val obj = item as? kotlinx.serialization.json.JsonObject ?: return@forEach
        val filename = obj["filename"]?.jsonPrimitive?.content ?: return@forEach
        val format = obj["format"]?.jsonPrimitive?.content
        val kind = when {
            format != null && format.startsWith("video/") -> OutputKind.Video
            format != null && format.startsWith("image/") -> OutputKind.Image
            isVideoFilename(filename) -> OutputKind.Video
            else -> OutputKind.Image
        }
        refs.add(
            OutputRef(
                filename = filename,
                subfolder = obj["subfolder"]?.jsonPrimitive?.content ?: "",
                type = obj["type"]?.jsonPrimitive?.content ?: "output",
                kind = kind
            )
        )
    }
    return refs
}

fun JsonObject.collectImageRefs(nodeId: String): List<OutputRef> {
    return collectOutputRefs(nodeId).filter { it.kind == OutputKind.Image }
}
