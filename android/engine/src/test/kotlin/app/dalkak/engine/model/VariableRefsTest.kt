package app.dalkak.engine.model

import app.dalkak.engine.expr.Expressions
import app.dalkak.engine.yaml.MacroParser
import app.dalkak.engine.yaml.MacroWriter
import app.dalkak.engine.yaml.ParseResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

class VariableRefsTest {
    private fun doc(body: String): MacroDoc {
        val text = "dalkak: 1\nid: sample\nname: S\nversion: 1.0.0\n" + body.trimIndent() + "\n"
        return assertIs<ParseResult.Success>(MacroParser().parse(text), text).document
    }

    private fun MacroDoc.cond(): String = (steps.single() as Step.If).cond

    @Test
    fun quotedTextInAConditionIsALiteralNotAReference() {
        val d = doc("""
            vars:
              payload: {type: string, default: "{{vars.old}}"}
              old: {type: string}
            when: [{manual: {}}]
            do:
              - if: {cond: "{{vars.payload}} == '{{vars.old}}'", then: [{log: {message: x}}]}
        """)
        val renamed = VariableRefs.rename(d, mapOf("old" to "fresh"))
        assertEquals("{{vars.payload}} == '{{vars.old}}'", renamed.cond())
        assertEquals("{{vars.old}}", renamed.variables.first { it.name == "payload" }.default)
        assertEquals(0, VariableRefs.countUses(d, "old"))
    }

    @Test
    fun aConditionReferenceOutsideQuotesIsRenamedWhileTheQuotedOneStays() {
        val d = doc("""
            vars:
              old: {type: string}
            when: [{manual: {}}]
            do:
              - if: {cond: "{{ vars.old }} == '{{vars.old}}' and {{vars.old.x}} != 1", then: [{log: {message: x}}]}
        """)
        assertEquals("{{ vars.fresh }} == '{{vars.old}}' and {{vars.fresh.x}} != 1", VariableRefs.rename(d, mapOf("old" to "fresh")).cond())
        assertEquals(2, VariableRefs.countUses(d, "old"))
    }

    @Test
    fun aTemplateNameIsRenamedAndAPlainNameToo() {
        val d = doc("""
            vars:
              old: {type: string}
            when: [{manual: {}}]
            if:
              - var.equals: {name: "{{vars.old}}", value: a}
              - var.equals: {name: old, value: a}
            do:
              - var.set: {name: "{{vars.old}}", value: a}
              - var.set: {name: old, value: a}
        """)
        val renamed = VariableRefs.rename(d, mapOf("old" to "fresh"))
        assertEquals(listOf("{{vars.fresh}}", "fresh"), renamed.conditions.map { it.parameters["name"] })
        assertEquals(listOf("{{vars.fresh}}", "fresh"), renamed.steps.map { (it as Step.Action).parameters["name"] })
        assertEquals(4, VariableRefs.countUses(d, "old"))
        assertEquals(4, VariableRefs.countUses(renamed, "fresh"))
    }

    @Test
    fun spacingTheEngineAcceptsInsideBracesIsFollowed() {
        val spaced = "{{\u001Cvars.old\u001C}}"
        val d = doc("""
            vars:
              old: {type: string}
            when: [{manual: {}}]
            do:
              - log: {message: "a $spaced b"}
              - if: {cond: "$spaced == 1", then: [{log: {message: x}}]}
        """.replace("\u001C", "\\u001C"))
        val message = (d.steps[0] as Step.Action).parameters["message"] as String
        assertEquals("a $spaced b", message)
        val renamed = VariableRefs.rename(d, mapOf("old" to "fresh"))
        assertEquals("a {{\u001Cvars.fresh\u001C}} b", (renamed.steps[0] as Step.Action).parameters["message"])
        assertEquals("{{\u001Cvars.fresh\u001C}} == 1", (renamed.steps[1] as Step.If).cond)
        assertEquals(2, VariableRefs.countUses(d, "old"))
    }

    @Test
    fun aNameThatOnlyStartsLikeTheVariableIsLeftAlone() {
        val d = doc("""
            vars:
              old: {type: string}
              old2: {type: string}
            when: [{manual: {}}]
            do:
              - log: {message: "{{vars.old2}} {{vars.old-foo}} {{vars.old}}"}
              - log: {message: "{{vars.old2}} {{vars.old.a}}"}
              - log: {message: "{{vars.old2}}"}
        """)
        val renamed = VariableRefs.rename(d, mapOf("old" to "fresh"))
        // `{{vars.old-foo}}` is not a valid reference at all, so that whole text is left as it is.
        assertEquals("{{vars.old2}} {{vars.old-foo}} {{vars.old}}", (renamed.steps[0] as Step.Action).parameters["message"])
        assertEquals("{{vars.old2}} {{vars.fresh.a}}", (renamed.steps[1] as Step.Action).parameters["message"])
        assertEquals(1, VariableRefs.countUses(d, "old"))
        assertEquals(2, VariableRefs.countUses(d, "old2"))
    }

    @Test
    fun everyPlaceAVariableIsUsedIsFollowed() {
        val d = doc("""
            vars:
              old: {type: string}
              old2: {type: string}
            when: [{notification.received: {app: "{{vars.old}}"}}]
            if:
              - expr: {cond: "{{vars.old}} == 1"}
              - var.equals: {name: old, value: "{{ vars.old }}"}
            do:
              - var.set: {name: old, value: "x"}
              - http.request: {url: "{{vars.old2}}/{{vars.old.a}}", headers: {H: "{{vars.old}}"}, body: {list: ["{{vars.old}}", 1]}}
              - if: {cond: "{{vars.old}} != 2", then: [{log: {message: "{{vars.old}}"}}], else: [{repeat: {while: "{{vars.old}} == 3", do: [{call: {macro: other, args: {k: "{{vars.old}}"}}}]}}]}
            on_error:
              - log: {message: "{{vars.old}}"}
        """)
        assertEquals(13, VariableRefs.countUses(d, "old"))
        val renamed = VariableRefs.rename(d, mapOf("old" to "fresh"))
        val text = MacroWriter().write(renamed)
        assertEquals(0, VariableRefs.countUses(renamed, "old"), text)
        assertEquals(13, VariableRefs.countUses(renamed, "fresh"))
        assertEquals(1, VariableRefs.countUses(renamed, "old2"))
        assertEquals(d, VariableRefs.rename(d, mapOf("old" to "old")))
    }

    @Test
    fun twoNamesCanSwap() {
        val d = doc("""
            vars:
              a: {type: string}
              b: {type: string}
            when: [{manual: {}}]
            do:
              - log: {message: "{{vars.a}}|{{vars.b}}"}
              - if: {cond: "{{vars.a}} == {{vars.b}}", then: [{var.set: {name: a, value: x}}]}
        """)
        val swapped = VariableRefs.rename(d, mapOf("a" to "b", "b" to "a"))
        assertEquals("{{vars.b}}|{{vars.a}}", (swapped.steps[0] as Step.Action).parameters["message"])
        assertEquals("{{vars.b}} == {{vars.a}}", swapped.steps[1].let { (it as Step.If).cond })
        assertEquals("b", ((swapped.steps[1] as Step.If).thenSteps.single() as Step.Action).parameters["name"])
        assertNotEquals(d, swapped)
    }

    @Test
    fun expressionAndTemplateRewritersKeepEverythingElse() {
        assertEquals("{{ b }} contains \"{{a}}\" and 'x'", Expressions.mapReferences("{{ a }} contains \"{{a}}\" and 'x'") { if (it == "a") "b" else null })
        assertFailsWith<IllegalArgumentException> { Expressions.mapReferences("{{a} == 1") { null } }
    }

    @Test
    fun aComputedVariableNameIsCountedNotFollowed() {
        val d = doc("""
            vars:
              target: {type: string, default: old}
              old: {type: string}
            when: [{manual: {}}]
            if:
              - var.equals: {name: "{{vars.target}}", value: x}
              - var.equals: {name: old, value: x}
            do:
              - var.set: {name: "{{vars.target}}", value: a}
              - var.set: {name: old, value: a}
              - if: {cond: "1 == 1", then: [{var.set: {name: "n_{{vars.target}}", value: a}}], else: [{repeat: {times: 2, do: [{var.set: {name: "{{vars.target}}", value: b}}]}}]}
            on_error:
              - var.set: {name: "{{vars.target}}", value: c}
        """)
        assertEquals(5, VariableRefs.computedNameUses(d))
        // the default `old` is a plain value and is not renamed; the plain names are
        val renamed = VariableRefs.rename(d, mapOf("old" to "fresh"))
        assertEquals("old", renamed.variables.first { it.name == "target" }.default)
        assertEquals(5, VariableRefs.computedNameUses(renamed))
    }

    @Test
    fun anExpressionThatTokenizesIsRenamedEvenWhenItIsNotValid() {
        assertEquals("{{vars.fresh}} ==", Expressions.mapReferences("{{vars.old}} ==") { if (it == "vars.old") "vars.fresh" else null })
    }
}
