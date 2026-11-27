package app.dalkak.engine.registry

import app.dalkak.engine.model.durationMillis

enum class Kind { TRIGGER, CONDITION, ACTION }

enum class ParameterType { STRING, INTEGER, NUMBER, BOOLEAN, MAP, LIST, DURATION, ANY }

enum class Risk { LOW, MEDIUM, HIGH }

enum class BuildVariant { PLAY, FULL }

data class ParameterSpec(
    val name: String,
    val type: ParameterType,
    val required: Boolean = false,
    val default: Any? = null,
    val description: String,
    val permissions: Set<String> = emptySet(),
    val minimum: Long? = null,
    val maximum: Long? = null,
    val allowedValues: Set<String>? = null,
    val allowedElements: Set<String>? = null,
    val positiveDuration: Boolean = false,
    val token: Boolean = false,
    val clockTime: Boolean = false,
) {
    fun accepts(value: Any?): Boolean {
        if (!type.accepts(value)) return false
        if (allowedValues != null && (value !is String || value !in allowedValues)) return false
        if (allowedElements != null && (value !is List<*> || value.any { it !is String || it !in allowedElements })) return false
        if (value is Number && minimum != null && value.toLong() < minimum) return false
        if (value is Number && maximum != null && value.toLong() > maximum) return false
        if (positiveDuration && value is String && durationMillis(value) == 0L) return false
        if (token && value is String && (!HTTP_METHOD.matches(value) || value.uppercase() !in HTTP_METHODS)) return false
        if (clockTime && value is String && !CLOCK_TIME.matches(value)) return false
        return true
    }

    fun constraintDescription(): String? = when {
        allowedValues != null -> "one of ${allowedValues.sorted().joinToString(", ")}"
        allowedElements != null -> "a list of ${allowedElements.sorted().joinToString(", ")}"
        minimum != null && maximum != null -> "between $minimum and $maximum"
        minimum != null -> "at least $minimum"
        maximum != null -> "at most $maximum"
        positiveDuration -> "a positive duration"
        token -> "one of ${HTTP_METHODS.sorted().joinToString(", ")}"
        clockTime -> "an HH:mm 24-hour time"
        else -> null
    }

    private companion object {
        val HTTP_METHOD = Regex("[!#\$%&'*+.^_`|~0-9A-Za-z-]+")
        val HTTP_METHODS = setOf("GET", "POST", "HEAD", "OPTIONS", "PUT", "DELETE", "TRACE", "PATCH")
        val CLOCK_TIME = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
    }
}

/**
 * Actions the engine never repeats, whatever the step's `retry` says: a second attempt after a failure whose outcome is
 * unknown (the send may have gone out) would send the same message twice. `sms.send` is the one today.
 */
val NO_RETRY_ACTIONS: Set<String> = setOf("sms.send")

/** Actions whose handler gets the step's `timeout` (in milliseconds) as an extra parameter, to keep its own deadline inside the step's. */
val TIMEOUT_AWARE_ACTIONS: Set<String> = setOf("http.request", "sms.send")

fun ParameterType.accepts(value: Any?): Boolean = when (this) {
    ParameterType.STRING -> value is String
    ParameterType.INTEGER -> value is Byte || value is Short || value is Int || value is Long
    ParameterType.NUMBER -> value is Number
    ParameterType.BOOLEAN -> value is Boolean
    ParameterType.MAP -> value is Map<*, *>
    ParameterType.LIST -> value is List<*>
    ParameterType.DURATION -> value is String && durationMillis(value) != null
    ParameterType.ANY -> true
}

data class Definition(
    val id: String,
    val kind: Kind,
    val title: String,
    val sentenceTemplate: String,
    val keywords: Set<String>,
    val parameters: List<ParameterSpec> = emptyList(),
    val permissions: Set<String> = emptySet(),
    val risk: Risk = Risk.LOW,
    val osNote: String? = null,
    val variants: Set<BuildVariant> = setOf(BuildVariant.PLAY, BuildVariant.FULL),
    val outputFields: Set<String>? = null,
) {
    fun requiredPermissions(configured: Map<String, Any?>): Set<String> = buildSet {
        addAll(permissions)
        parameters.filter { it.name in configured || it.default != null }.forEach { addAll(it.permissions) }
    }

    /** Values are inserted once so user data containing braces stays literal. */
    fun describe(parameters: Map<String, Any?>): String = PLACEHOLDER.replace(sentenceTemplate) { match ->
        val name = match.groupValues[1]
        val spec = this.parameters.firstOrNull { it.name == name }
        val value = parameters[name] ?: spec?.default
        when {
            name == "enabled" && value is Boolean -> if (value) "켜기" else "끄기"
            value != null && value != "" -> value.toString()
            name == "enabled" -> "(켜기/끄기)"
            // No value yet: show what goes here in parentheses so the sentence still reads, e.g. "(요청 URL)에 HTTP 요청".
            else -> "(${(spec?.description ?: name).substringBefore('(').trim()})"
        }
    }

    private companion object {
        val PLACEHOLDER = Regex("\\{([a-z_]+)\\}")
    }
}

object Registry {
    private val fullOnly = setOf(BuildVariant.FULL)
    private val ssid = ParameterSpec(
        "ssid", ParameterType.STRING, description = "선택할 Wi-Fi 이름",
        permissions = setOf("android.permission.ACCESS_FINE_LOCATION"),
    )

    val definitions: List<Definition> = listOf(
        Definition(
            "manual", Kind.TRIGGER, "수동 실행", "직접 실행하면", setOf("수동", "직접", "manual", "widget", "위젯", "타일"),
            listOf(p("source", ParameterType.STRING, "앱, 위젯 또는 빠른 설정 타일", allowedValues = setOf("app", "widget", "tile"))),
        ),
        Definition(
            "time.at", Kind.TRIGGER, "정해진 시각", "{at}에", setOf("시간", "시각", "알람", "time", "schedule"),
            listOf(p("at", ParameterType.STRING, "실행 시각", true, clockTime = true)),
            permissions = setOf("android.permission.SCHEDULE_EXACT_ALARM"),
            osNote = "정확한 시각 실행에는 Android의 정확한 알람 접근 허용이 필요할 수 있습니다.",
        ),
        Definition(
            "time.every", Kind.TRIGGER, "일정 간격", "{interval}마다", setOf("주기", "간격", "반복", "time", "interval"),
            listOf(p("interval", ParameterType.DURATION, "실행 간격", true, positiveDuration = true)),
        ),
        Definition(
            "battery.level", Kind.TRIGGER, "배터리 잔량", "배터리가 {percent}%가 되면", setOf("배터리", "잔량", "battery", "level"),
            listOf(p("percent", ParameterType.INTEGER, "기준 배터리 잔량(0~100)", true, minimum = 0, maximum = 100)),
        ),
        Definition("power.connected", Kind.TRIGGER, "전원 연결", "충전기를 연결하면", setOf("전원", "충전", "power", "connected")),
        Definition("power.disconnected", Kind.TRIGGER, "전원 분리", "충전기를 분리하면", setOf("전원", "충전", "power", "disconnected")),
        Definition(
            "wifi.connected", Kind.TRIGGER, "Wi-Fi 연결", "Wi-Fi에 연결되면", setOf("와이파이", "연결", "wifi", "connected"),
            listOf(ssid),
            permissions = setOf("android.permission.ACCESS_WIFI_STATE"),
            osNote = "Android 버전에 따라 SSID를 읽으려면 위치 접근이 필요할 수 있습니다.",
        ),
        Definition(
            "wifi.disconnected", Kind.TRIGGER, "Wi-Fi 연결 해제", "Wi-Fi 연결이 끊어지면", setOf("와이파이", "해제", "wifi", "disconnected"),
            listOf(ssid),
            permissions = setOf("android.permission.ACCESS_WIFI_STATE"),
            osNote = "Android 버전에 따라 SSID를 읽으려면 위치 접근이 필요할 수 있습니다.",
        ),
        Definition(
            "notification.received", Kind.TRIGGER, "알림 수신", "{app} 앱 알림을 받으면", setOf("알림", "수신", "notification", "received", "문자열"),
            listOf(
                p("app", ParameterType.STRING, "알림을 보낸 앱 패키지"),
                p("text_contains", ParameterType.STRING, "알림 본문에 포함될 텍스트"),
            ),
            permissions = setOf("notification-listener"), risk = Risk.MEDIUM,
            osNote = "사용자가 알림 접근을 허용해야 합니다. 알림 내용이 매크로에 전달됩니다.",
        ),
        Definition(
            "boot.completed", Kind.TRIGGER, "기기 시작", "기기가 시작되면", setOf("부팅", "시작", "boot", "reboot"),
            permissions = setOf("android.permission.RECEIVE_BOOT_COMPLETED"),
        ),
        Definition(
            "intent.received", Kind.TRIGGER, "인텐트 수신", "{action} 인텐트를 받으면", setOf("인텐트", "방송", "intent", "broadcast", "adb"),
            listOf(p("action", ParameterType.STRING, "수신할 인텐트 액션", true)),
            osNote = "Android의 백그라운드 브로드캐스트 제한이 적용될 수 있습니다.",
        ),
        Definition(
            "webhook", Kind.TRIGGER, "웹훅", "웹훅 요청을 받으면", setOf("웹훅", "서버", "webhook", "http"),
            permissions = setOf("android.permission.INTERNET"), risk = Risk.MEDIUM,
            osNote = "서버 중계가 준비되어야 사용할 수 있습니다.",
        ),
        Definition(
            "sms.received", Kind.TRIGGER, "문자 수신", "문자를 받으면", setOf("문자", "수신", "sms", "message"),
            listOf(p("from", ParameterType.STRING, "발신 번호")),
            permissions = setOf("android.permission.RECEIVE_SMS"), risk = Risk.HIGH,
            osNote = "Play 변형에서는 제공되지 않습니다.", variants = fullOnly,
        ),

        Definition(
            "battery.above", Kind.CONDITION, "배터리 잔량 이상", "배터리가 {percent}%보다 높으면", setOf("배터리", "이상", "battery", "above"),
            listOf(p("percent", ParameterType.INTEGER, "기준 배터리 잔량(0~100)", true, minimum = 0, maximum = 100)),
        ),
        Definition(
            "battery.below", Kind.CONDITION, "배터리 잔량 이하", "배터리가 {percent}%보다 낮으면", setOf("배터리", "이하", "battery", "below"),
            listOf(p("percent", ParameterType.INTEGER, "기준 배터리 잔량(0~100)", true, minimum = 0, maximum = 100)),
        ),
        Definition(
            "time.between", Kind.CONDITION, "시간 범위", "{start}부터 {end} 사이면", setOf("시간", "범위", "time", "between"),
            listOf(p("start", ParameterType.STRING, "시작 시각", true, clockTime = true),
                p("end", ParameterType.STRING, "종료 시각", true, clockTime = true)),
        ),
        Definition(
            "day.of_week", Kind.CONDITION, "요일", "{days} 요일이면", setOf("요일", "주중", "주말", "day", "weekday"),
            listOf(p("days", ParameterType.LIST, "실행할 요일 목록", true,
                allowedElements = setOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"))),
        ),
        Definition(
            "wifi.is_connected", Kind.CONDITION, "Wi-Fi 연결 상태", "Wi-Fi에 연결되어 있으면", setOf("와이파이", "연결", "wifi", "connected"),
            listOf(ssid),
            permissions = setOf("android.permission.ACCESS_WIFI_STATE"),
            osNote = "Android 버전에 따라 SSID를 읽으려면 위치 접근이 필요할 수 있습니다.",
        ),
        Definition("power.is_charging", Kind.CONDITION, "충전 중", "충전 중이면", setOf("충전", "전원", "power", "charging")),
        Definition(
            "var.equals", Kind.CONDITION, "변수 비교", "{name} 값이 {value}이면", setOf("변수", "비교", "var", "equals"),
            listOf(p("name", ParameterType.STRING, "비교할 변수 이름", true), p("value", ParameterType.ANY, "비교할 값", true)),
        ),
        Definition(
            "expr", Kind.CONDITION, "조건식", "{cond}이면", setOf("조건식", "표현식", "expr", "expression"),
            listOf(p("cond", ParameterType.STRING, "평가할 조건식", true)),
        ),

        Definition(
            "notify", Kind.ACTION, "알림 표시", "{title} 알림을 표시", setOf("알림", "표시", "notify", "notification"),
            listOf(p("title", ParameterType.STRING, "알림 제목", true), p("text", ParameterType.STRING, "알림 본문", true)),
            permissions = setOf("android.permission.POST_NOTIFICATIONS"),
            osNote = "Android 13 이상에서 알림 권한 허용이 필요합니다.",
        ),
        Definition(
            "http.request", Kind.ACTION, "HTTP 요청", "{url}에 HTTP 요청", setOf("웹", "서버", "전송", "http", "request", "api"),
            listOf(
                p("method", ParameterType.STRING, "HTTP 메서드", default = "GET", token = true),
                p("url", ParameterType.STRING, "요청 URL", true),
                p("headers", ParameterType.MAP, "요청 헤더"),
                p("body", ParameterType.ANY, "요청 본문"),
            ),
            permissions = setOf("android.permission.INTERNET"), risk = Risk.MEDIUM,
        ),
        Definition(
            "var.set", Kind.ACTION, "변수 설정", "{name} 변수에 값 저장", setOf("변수", "저장", "설정", "var", "set"),
            listOf(p("name", ParameterType.STRING, "변수 이름", true), p("value", ParameterType.ANY, "저장할 값", true)),
            outputFields = setOf("value"),
        ),
        Definition(
            "log", Kind.ACTION, "기록 남기기", "기록 남기기: \"{message}\"", setOf("기록", "로그", "log", "record"),
            listOf(p("message", ParameterType.STRING, "남길 메시지", true)),
            outputFields = setOf("message"),
        ),
        Definition(
            "wait", Kind.ACTION, "기다리기", "{for} 기다리기", setOf("대기", "기다리기", "wait", "delay"),
            listOf(p("for", ParameterType.DURATION, "대기 시간", true)),
            outputFields = emptySet(),
        ),
        Definition(
            "vibrate", Kind.ACTION, "진동", "{for} 동안 진동", setOf("진동", "vibrate", "haptic"),
            listOf(p("for", ParameterType.DURATION, "진동 시간", default = "500ms")),
            permissions = setOf("android.permission.VIBRATE"),
        ),
        Definition(
            "tts.speak", Kind.ACTION, "텍스트 읽기", "\"{text}\" 읽기", setOf("읽기", "말하기", "음성", "tts", "speak"),
            listOf(p("text", ParameterType.STRING, "읽을 텍스트", true)),
        ),
        Definition(
            "volume.set", Kind.ACTION, "음량 설정", "음량을 {level}로 설정", setOf("음량", "볼륨", "volume", "sound"),
            // A percentage of the stream's range: the step count differs per device and stream, so a raw step has no portable meaning.
            listOf(p("level", ParameterType.INTEGER, "설정할 음량(0~100%)", true, minimum = 0, maximum = 100),
                p("stream", ParameterType.STRING, "음량 종류", default = "music", allowedValues = setOf(
                    "voice_call", "system", "ring", "music", "alarm", "notification", "dtmf"))),
            permissions = setOf("android.permission.MODIFY_AUDIO_SETTINGS"),
        ),
        Definition(
            "ringer.set", Kind.ACTION, "벨소리 모드 설정", "벨소리 모드를 {mode}로 설정", setOf("벨소리", "무음", "진동", "ringer", "silent"),
            listOf(p("mode", ParameterType.STRING, "벨소리 모드", true, allowedValues = setOf("normal", "vibrate", "silent"))),
            permissions = setOf("android.permission.MODIFY_AUDIO_SETTINGS"),
            osNote = "방해 금지 모드와 관련된 변경은 별도 접근 허용이 필요할 수 있습니다.",
        ),
        Definition(
            "app.open", Kind.ACTION, "앱 열기", "{package} 앱 열기", setOf("앱", "열기", "실행", "app", "open"),
            listOf(p("package", ParameterType.STRING, "앱 패키지 이름", true)),
            osNote = "백그라운드에서 앱 화면을 여는 동작은 Android 버전에 따라 제한됩니다.",
        ),
        Definition(
            "url.open", Kind.ACTION, "웹 주소 열기", "{url} 열기", setOf("주소", "브라우저", "웹", "url", "open"),
            listOf(p("url", ParameterType.STRING, "열 URL", true)),
            osNote = "백그라운드에서 화면을 여는 동작은 Android 버전에 따라 제한됩니다.",
        ),
        Definition(
            "clipboard.set", Kind.ACTION, "클립보드 복사", "텍스트를 클립보드에 복사", setOf("클립보드", "복사", "clipboard", "copy"),
            listOf(p("text", ParameterType.STRING, "복사할 텍스트", true)),
            osNote = "Android 10 이상에서 백그라운드 클립보드 접근은 제한됩니다.",
        ),
        Definition(
            "settings.open_panel", Kind.ACTION, "설정 패널 열기", "{panel} 설정 패널 열기", setOf("설정", "와이파이", "패널", "settings", "wifi", "panel"),
            listOf(p("panel", ParameterType.STRING, "열 설정 패널", default = "wifi",
                allowedValues = setOf("wifi", "internet_connectivity", "nfc", "volume"))),
            osNote = "Android 10 이상에서 Wi-Fi를 직접 켜거나 끌 수 없어 설정 패널을 엽니다.",
        ),
        Definition(
            "flashlight.set", Kind.ACTION, "손전등 설정", "손전등 {enabled}", setOf("손전등", "플래시", "flashlight", "torch"),
            listOf(p("enabled", ParameterType.BOOLEAN, "손전등을 켤지 여부", true)),
            permissions = setOf("android.permission.CAMERA"),
        ),
        Definition(
            "macro.enable", Kind.ACTION, "매크로 켜기", "{macro} 매크로 켜기", setOf("매크로", "켜기", "macro", "enable"),
            listOf(p("macro", ParameterType.STRING, "대상 매크로 ID", true)), risk = Risk.HIGH,
        ),
        Definition(
            "macro.disable", Kind.ACTION, "매크로 끄기", "{macro} 매크로 끄기", setOf("매크로", "끄기", "macro", "disable"),
            listOf(p("macro", ParameterType.STRING, "대상 매크로 ID", true)), risk = Risk.HIGH,
        ),
        Definition(
            "sms.send", Kind.ACTION, "문자 보내기", "{to}에 문자 보내기", setOf("문자", "보내기", "sms", "send"),
            listOf(p("to", ParameterType.STRING, "수신 번호", true), p("text", ParameterType.STRING, "문자 내용", true)),
            permissions = setOf("android.permission.SEND_SMS"), risk = Risk.HIGH,
            osNote = "Play 변형에서는 제공되지 않습니다. Android 권한과 이동통신 요금이 적용됩니다.", variants = fullOnly,
        ),
    )

    fun find(id: String, kind: Kind): Definition? = definitions.firstOrNull { it.id == id && it.kind == kind }

    fun search(query: String, preferKind: Kind? = null): List<Definition> {
        val terms = query.trim().lowercase().split(Regex("\\s+")).filter(String::isNotEmpty)
        return definitions.mapNotNull { definition ->
            val title = definition.title.lowercase()
            val id = definition.id.lowercase()
            val keywords = definition.keywords.map(String::lowercase)
            val score = terms.sumOf { term ->
                when {
                    title == term || id == term -> 4
                    title.startsWith(term) || id.startsWith(term) -> 3
                    title.contains(term) || id.contains(term) -> 2
                    keywords.any { it.contains(term) } -> 1
                    else -> 0
                }
            }
            if (terms.isEmpty() || terms.all { term -> title.contains(term) || id.contains(term) || keywords.any { it.contains(term) } }) {
                definition to score
            } else null
        }.sortedWith(
            compareByDescending<Pair<Definition, Int>> { it.first.kind == preferKind }
                .thenByDescending { it.second }
                .thenBy { it.first.title },
        ).map { it.first }
    }

    private fun p(
        name: String,
        type: ParameterType,
        description: String,
        required: Boolean = false,
        default: Any? = null,
        minimum: Long? = null,
        maximum: Long? = null,
        allowedValues: Set<String>? = null,
        allowedElements: Set<String>? = null,
        positiveDuration: Boolean = false,
        token: Boolean = false,
        clockTime: Boolean = false,
    ) = ParameterSpec(name, type, required, default, description, minimum = minimum, maximum = maximum,
        allowedValues = allowedValues, allowedElements = allowedElements,
        positiveDuration = positiveDuration, token = token, clockTime = clockTime)
}
