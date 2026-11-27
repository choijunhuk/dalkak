package app.dalkak

import app.dalkak.actions.httpBodyText
import app.dalkak.engine.model.StepOptions
import app.dalkak.engine.run.RunRecord

private val requestFields = setOf("method", "url", "timeout", "retry", "save_as", "continue_on_error")
private val recordedFields = requestFields + setOf("headerCount", "bodyBytes")

internal fun summarizeActionInput(
    typeId: String,
    parameters: Map<String, Any?>,
    options: StepOptions,
): Map<String, Any?> {
    if (typeId != "http.request") return parameters
    return buildMap {
        putAll(parameters.filterKeys { it in requestFields })
        options.timeout?.let { put("timeout", it) }
        options.retry?.let {
            put("retry", buildMap {
                put("max", it.max)
                put("backoff", it.backoff)
                it.whenOffline?.let { offline -> put("when_offline", offline.id) }
            })
        }
        options.saveAs?.let { put("save_as", it) }
        if (options.continueOnError) put("continue_on_error", true)
        put("headerCount", (parameters["headers"] as? Map<*, *>)?.size ?: 0)
        val body = parameters["body"]
        if (body == null || body is String || body is Number || body is Boolean || body is Map<*, *> || body is List<*>) {
            runCatching { httpBodyText(body).toByteArray(Charsets.UTF_8).size }.getOrNull()?.let { put("bodyBytes", it) }
        }
    }
}

/** Older records may contain request fields under keys changed by the engine's masker. */
internal fun RunRecord.withoutHttpRequestPayloads(): RunRecord =
    copy(steps = steps.map { step ->
        if (step.typeId == "http.request") step.copy(input = step.input.filterKeys { it in recordedFields }) else step
    })
