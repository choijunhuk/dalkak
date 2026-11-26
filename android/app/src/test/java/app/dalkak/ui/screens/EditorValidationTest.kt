package app.dalkak.ui.screens

import app.dalkak.R
import app.dalkak.engine.validate.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorValidationTest {
    @Test
    fun savedMacroIdChangeIsAnErrorAtIdLine() {
        val yaml = """
            dalkak: 1
            id: changed
            name: Sample
            version: 1.0.0
            enabled: true
            when: []
            do: []
        """.trimIndent()

        val issue = inspectYaml(yaml, "original").issues.single { it.path == "id" }
        assertEquals(Severity.ERROR, issue.severity)
        assertEquals(2, issue.line)
        assertTrue(issue.message.contains("복제"))
        assertFalse(inspectYaml(yaml, null).issues.any { it.path == "id" })
        assertFalse(inspectYaml(yaml, "changed").issues.any { it.path == "id" })
    }

    @Test
    fun commonYamlParserMessagesAreLocalizedAndUnknownMessagesRetained() {
        val translations = mapOf(
            R.string.editor_yaml_flow_list to "대괄호 목록에서 쉼표(,) 또는 닫는 대괄호(])가 필요해요.",
            R.string.editor_yaml_missing_colon to "키 뒤에 콜론(:)을 입력해 주세요.",
            R.string.editor_yaml_mapping_value to "들여쓰기와 콜론(:)을 확인해 주세요.",
            R.string.editor_yaml_flow_map to "중괄호 맵에서 쉼표(,) 또는 닫는 중괄호(})가 필요해요.",
        )
        val translate: (Int) -> String = { translations.getValue(it) }
        assertEquals(
            "YAML 문법을 확인하세요: 대괄호 목록에서 쉼표(,) 또는 닫는 대괄호(])가 필요해요.",
            editorIssueMessage("YAML 문법을 확인하세요: expected ',' or ']', but got :", translate),
        )
        assertEquals(
            "YAML 문법을 확인하세요: 키 뒤에 콜론(:)을 입력해 주세요.",
            editorIssueMessage("YAML 문법을 확인하세요: could not find expected ':'", translate),
        )
        assertEquals(
            "YAML 문법을 확인하세요: 들여쓰기와 콜론(:)을 확인해 주세요.",
            editorIssueMessage("YAML 문법을 확인하세요: mapping values are not allowed here", translate),
        )
        assertEquals(
            "YAML 문법을 확인하세요: 중괄호 맵에서 쉼표(,) 또는 닫는 중괄호(})가 필요해요.",
            editorIssueMessage("YAML 문법을 확인하세요: expected ',' or '}', but got :", translate),
        )
        assertEquals("YAML 문법을 확인하세요: unusual parser error",
            editorIssueMessage("YAML 문법을 확인하세요: unusual parser error", translate))
    }
}
