package app.dalkak.engine.registry

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RegistryTest {
    @Test
    fun sectionEightTypesAreCompleteAndUnique() {
        val triggers = setOf(
            "manual", "time.at", "time.every", "battery.level", "power.connected", "power.disconnected",
            "wifi.connected", "wifi.disconnected", "notification.received", "boot.completed", "intent.received",
            "webhook", "sms.received",
        )
        val conditions = setOf(
            "battery.above", "battery.below", "time.between", "day.of_week", "wifi.is_connected",
            "power.is_charging", "var.equals", "expr",
        )
        val actions = setOf(
            "notify", "http.request", "var.set", "log", "wait", "vibrate", "tts.speak", "volume.set",
            "ringer.set", "app.open", "url.open", "clipboard.set", "settings.open_panel", "flashlight.set",
            "macro.enable", "macro.disable", "sms.send",
        )

        assertEquals(triggers, Registry.definitions.filter { it.kind == Kind.TRIGGER }.map { it.id }.toSet())
        assertEquals(conditions, Registry.definitions.filter { it.kind == Kind.CONDITION }.map { it.id }.toSet())
        assertEquals(actions, Registry.definitions.filter { it.kind == Kind.ACTION }.map { it.id }.toSet())
        assertEquals(Registry.definitions.size, Registry.definitions.map { it.kind to it.id }.toSet().size)
        assertTrue(Registry.definitions.all { definition ->
            definition.title.isNotBlank() && definition.sentenceTemplate.isNotBlank() &&
                definition.keywords.any { it.any(Char::isLetter) } && definition.variants.isNotEmpty() &&
                definition.parameters.all { it.description.isNotBlank() }
        })
    }

    @Test
    fun exampleSchemasAndInstallWarnings() {
        val trigger = assertNotNull(Registry.find("notification.received", Kind.TRIGGER))
        assertEquals(setOf("app", "text_contains"), trigger.parameters.map { it.name }.toSet())
        assertEquals(Risk.MEDIUM, trigger.risk)
        assertTrue("notification-listener" in trigger.permissions)

        val request = assertNotNull(Registry.find("http.request", Kind.ACTION))
        assertEquals(setOf("method", "url", "headers", "body"), request.parameters.map { it.name }.toSet())
        assertEquals(setOf("url"), request.parameters.filter { it.required }.map { it.name }.toSet())
        assertEquals(Risk.MEDIUM, request.risk)
        assertTrue("android.permission.INTERNET" in request.permissions)

        val send = assertNotNull(Registry.find("sms.send", Kind.ACTION))
        assertEquals(setOf(BuildVariant.FULL), send.variants)
        assertEquals(Risk.HIGH, send.risk)
        assertTrue("android.permission.SEND_SMS" in send.permissions)
        assertEquals(setOf(BuildVariant.FULL), Registry.find("sms.received", Kind.TRIGGER)?.variants)
        assertTrue(Registry.definitions.filter { it.id !in setOf("sms.send", "sms.received") }
            .all { BuildVariant.PLAY in it.variants && BuildVariant.FULL in it.variants })

        assertTrue(assertNotNull(Registry.find("settings.open_panel", Kind.ACTION)).osNote!!.contains("Android 10"))
    }

    @Test
    fun preferredKindRanksAheadOfTextRelevance() {
        val matches = Registry.search("battery", Kind.CONDITION)
        assertTrue(matches.isNotEmpty())
        assertEquals(Kind.CONDITION, matches.first().kind)
        assertTrue(matches.any { it.kind == Kind.TRIGGER })
        assertEquals("notification.received", Registry.search("notification.received").first().id)
        assertTrue(Registry.search("와이파이").any { it.id == "wifi.connected" })
        assertTrue(Registry.search("battery nonexistent").isEmpty())
        assertFalse(Registry.search("sms", Kind.ACTION).first().kind == Kind.TRIGGER)
    }

    @Test
    fun volumeLevelIsAPercentageAndTheStreamDefaultsToMusic() {
        val volume = assertNotNull(Registry.find("volume.set", Kind.ACTION))
        val level = volume.parameters.first { it.name == "level" }
        assertTrue(level.accepts(0) && level.accepts(100))
        assertFalse(level.accepts(-1) || level.accepts(101))
        assertEquals("music", volume.parameters.first { it.name == "stream" }.default)
    }

    // An app cannot write the accessibility stream: Android drops the write without an error.
    @Test
    fun volumeStreamsLeaveOutAccessibility() {
        val stream = assertNotNull(Registry.find("volume.set", Kind.ACTION)).parameters.first { it.name == "stream" }
        assertFalse(stream.accepts("accessibility"))
        assertTrue(stream.accepts("music") && stream.accepts("dtmf"))
    }

    @Test
    fun descriptionsUseConfiguredValuesOnce() {
        val notification = assertNotNull(Registry.find("notification.received", Kind.TRIGGER))
        assertEquals("신한 앱 알림을 받으면", notification.describe(mapOf("app" to "신한")))
        assertEquals("(알림을 보낸 앱 패키지) 앱 알림을 받으면", notification.describe(emptyMap()))
        assertEquals("{{vars.token}} 앱 알림을 받으면", notification.describe(mapOf("app" to "{{vars.token}}")))
    }

    @Test
    fun logDescriptionQuotesActualMessageNaturally() {
        val log = assertNotNull(Registry.find("log", Kind.ACTION))
        assertEquals("기록 남기기: \"Never run\"", log.describe(mapOf("message" to "Never run")))
        assertEquals("2s 기다리기", assertNotNull(Registry.find("wait", Kind.ACTION)).describe(mapOf("for" to "2s")))
        assertEquals("500ms 동안 진동", assertNotNull(Registry.find("vibrate", Kind.ACTION)).describe(emptyMap()))
        assertEquals("\"안녕하세요\" 읽기", assertNotNull(Registry.find("tts.speak", Kind.ACTION)).describe(mapOf("text" to "안녕하세요")))
        val flashlight = assertNotNull(Registry.find("flashlight.set", Kind.ACTION))
        assertEquals("손전등 켜기", flashlight.describe(mapOf("enabled" to true)))
        assertEquals("손전등 끄기", flashlight.describe(mapOf("enabled" to false)))
    }

    @Test
    fun anExplicitEmptyStringReadsLikeNoValue() {
        val log = assertNotNull(Registry.find("log", Kind.ACTION))
        assertEquals("기록 남기기: \"(남길 메시지)\"", log.describe(mapOf("message" to "")))
        assertEquals("기록 남기기: \"(남길 메시지)\"", log.describe(emptyMap()))
        assertEquals("기록 남기기: \"hi\"", log.describe(mapOf("message" to "hi")))
        assertEquals("(요청 URL)에 HTTP 요청", assertNotNull(Registry.find("http.request", Kind.ACTION)).describe(mapOf("url" to "")))
    }

    @Test
    fun blankValuesReadAsParenthesizedParameterNames() {
        assertEquals("(요청 URL)에 HTTP 요청", assertNotNull(Registry.find("http.request", Kind.ACTION)).describe(emptyMap()))
        assertEquals("배터리가 (기준 배터리 잔량)%가 되면", assertNotNull(Registry.find("battery.level", Kind.TRIGGER)).describe(emptyMap()))
        assertEquals("손전등 (켜기/끄기)", assertNotNull(Registry.find("flashlight.set", Kind.ACTION)).describe(emptyMap()))
        assertEquals("(대기 시간) 기다리기", assertNotNull(Registry.find("wait", Kind.ACTION)).describe(emptyMap()))
        assertEquals("벨소리 모드를 (벨소리 모드)로 설정", assertNotNull(Registry.find("ringer.set", Kind.ACTION)).describe(emptyMap()))
    }

    @Test
    fun everyTemplateRendersNaturallyWithBlankValues() {
        Registry.definitions.forEach { definition ->
            val text = definition.describe(emptyMap())
            assertFalse("설정한" in text, "${definition.id}: $text")
            assertFalse("{" in text || "()" in text, "${definition.id}: $text")
            // Every blank placeholder shows as "(...)", so a particle never attaches to a missing word.
            val placeholders = Regex("\\{([a-z_]+)\\}").findAll(definition.sentenceTemplate).map { it.groupValues[1] }
            placeholders.forEach { name ->
                val spec = definition.parameters.firstOrNull { it.name == name }
                if (spec?.default == null) assertTrue("(" in text && ")" in text, "${definition.id}: $text")
            }
        }
    }

    @Test
    fun userVisibleTextHasNoMilestoneNames() {
        val milestone = Regex("\\bM[0-6]\\b")
        Registry.definitions.forEach { definition ->
            val visible = listOfNotNull(definition.title, definition.sentenceTemplate, definition.osNote) +
                definition.parameters.map { it.description }
            visible.forEach { assertFalse(milestone.containsMatchIn(it), "${definition.id}: $it") }
        }
    }
}
