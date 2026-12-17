package bridge.phone

import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.*
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(ExperimentalGenAiApi::class)
class Nano(private val catalog: ToolCatalog) : LocalModel {
    private fun tools(allowed: Set<Capability>) = allowed.map { cap ->
        val spec = catalog.definition(cap)
        val props = spec.getJSONObject("inputSchema").getJSONObject("properties")
        val params = props.keys().asSequence().associateWith { key ->
            val field = props.getJSONObject(key)
            FunctionSchema(type = FunctionType.NUMBER, description = field.optString("description", key))
        }
        FunctionDeclaration(cap.tool, spec.getString("description"),
            FunctionSchema(type = FunctionType.OBJECT, properties = params, required = params.keys.toList()))
    }

    private var preview = false

    private fun client(usePreview: Boolean) = if (usePreview) {
        Generation.getClient(generationConfig {
            modelConfig = modelConfig {
                releaseStage = ModelReleaseStage.PREVIEW
                preference = ModelPreference.FAST
            }
        })
    } else Generation.getClient()

    override suspend fun available(): Boolean {
        // Only use a preview already provisioned by AICore. Never enroll or download.
        preview = false
        if (ready(false)) return true
        preview = ready(true)
        return preview
    }

    private suspend fun ready(usePreview: Boolean): Boolean = try {
        withTimeoutOrNull(4000) {
            val client = client(usePreview)
            try {
                val status = client.checkStatus()
                val features = if (status == FeatureStatus.AVAILABLE) client.getAvailableFeatures() else emptyList()
                android.util.Log.i("BridgeNano", "preview=$usePreview status=$status features=$features")
                status == FeatureStatus.AVAILABLE && Feature.FUNCTION_CALLING in features
            } finally { client.close() }
        } == true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("BridgeNano", "preview=$usePreview check failed", e)
        false
    } catch (e: LinkageError) {
        android.util.Log.w("BridgeNano", "preview=$usePreview not linked", e)
        false
    }

    /** True when Android supports Gemini Nano here but has not downloaded it yet. */
    suspend fun downloadable(): Boolean = try {
        withTimeoutOrNull(4000) {
            val client = client(false)
            try { client.checkStatus() in setOf(FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING) } finally { client.close() }
        } == true
    } catch (e: CancellationException) { throw e } catch (_: Exception) { false } catch (_: LinkageError) { false }

    /**
     * Ask AICore to download the stable Gemini Nano model. Only on an explicit user tap. AICore owns the
     * download and storage. [progress] gets a percentage when the size is known. Returns true when ready.
     */
    suspend fun download(progress: (Int) -> Unit): Boolean {
        val client = client(false)
        var total = 0L
        var ok = false
        try {
            client.download().collect { status ->
                when (status) {
                    is com.google.mlkit.genai.common.DownloadStatus.DownloadStarted -> total = status.bytesToDownload
                    is com.google.mlkit.genai.common.DownloadStatus.DownloadProgress ->
                        if (total > 0) progress((status.totalBytesDownloaded * 100 / total).toInt().coerceIn(0, 100))
                    is com.google.mlkit.genai.common.DownloadStatus.DownloadCompleted -> ok = true
                    is com.google.mlkit.genai.common.DownloadStatus.DownloadFailed ->
                        android.util.Log.w("BridgeNano", "download failed", status.e)
                    else -> Unit
                }
            }
        } finally { client.close() }
        return ok && available()
    }

    private fun declarations(tools: List<ToolSpec>) = tools.map { t ->
        val params = t.integers.mapValues { (_, d) -> FunctionSchema(type = FunctionType.NUMBER, description = d) }
        FunctionDeclaration(t.name, t.description,
            FunctionSchema(type = FunctionType.OBJECT, properties = params, required = params.keys.toList()))
    }

    override suspend fun propose(text: String, allowed: Set<Capability>): List<Proposal> =
        generate(instructions(allowed), text, tools(allowed)).second

    override suspend fun call(system: String, text: String, tools: List<ToolSpec>): List<Proposal> =
        generate(system, text, declarations(tools)).second

    override suspend fun write(system: String, text: String): String? = generate(system, text, emptyList()).first

    private suspend fun generate(system: String, text: String, tools: List<FunctionDeclaration>): Pair<String?, List<Proposal>> {
        val client = client(preview)
        try {
            val request = generateContentRequest(SystemInstruction(system), TextPart(text)) {
                if (tools.isNotEmpty()) setTools(tools)
                temperature = 0.1f
            }
            val candidate = client.generateContent(request).candidates.singleOrNull() ?: return null to emptyList()
            return candidate.text to candidate.functionCalls.map { call ->
                Proposal(call.name, call.arguments.mapValues { (_, arg) ->
                    when (arg) {
                        is FunctionArgValue.DoubleValue -> arg.value
                        is FunctionArgValue.IntValue -> arg.value
                        is FunctionArgValue.LongValue -> arg.value
                        else -> null
                    }
                })
            }
        } catch (e: GenAiException) {
            when (e.errorCode) {
                GenAiException.ErrorCode.NOT_AVAILABLE, GenAiException.ErrorCode.NOT_SUPPORTED,
                GenAiException.ErrorCode.FEATURE_NOT_FOUND, GenAiException.ErrorCode.AICORE_INCOMPATIBLE,
                GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE -> throw NanoUnavailable()
                else -> if (e.errorCode == 30) throw NanoUnavailable() else throw e // 30: background use blocked
            }
        } finally { client.close() }
    }
}
