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
    if (typeId == "sms.send") return smsInput(parameters)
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

/**
 * What a record keeps of a sent text message: the number cut to its last 4 digits (`***5678`) and the length of the
 * text, never the text. A value that is not a string (a reference that did not resolve) leaves out its field.
 */
private fun smsInput(parameters: Map<String, Any?>): Map<String, Any?> = buildMap {
    (parameters["to"] as? String)?.let { put("to", "***" + it.filter(Char::isDigit).takeLast(4)) }
    (parameters["text"] as? String)?.let { put("textLength", it.length) }
}

/** Older records may contain request fields under keys changed by the engine's masker, or a sent message's number and text. */
internal fun RunRecord.withoutHttpRequestPayloads(): RunRecord =
    copy(steps = steps.map { step ->
        when {
            step.typeId == "http.request" -> step.copy(input = step.input.filterKeys { it in recordedFields })
            step.typeId == "sms.send" -> step.copy(input = smsRecordedInput(step.input))
            else -> step
        }
    })

/** An old record held the whole number and text: only a masked number and a length are kept (applying this twice changes nothing more). */
private fun smsRecordedInput(input: Map<String, Any?>): Map<String, Any?> = buildMap {
    (input["to"] as? String)?.let { put("to", "***" + it.filter(Char::isDigit).takeLast(4)) }
    (input["textLength"] as? Number)?.let { put("textLength", it) }
    (input["text"] as? String)?.let { put("textLength", it.length) }
}
