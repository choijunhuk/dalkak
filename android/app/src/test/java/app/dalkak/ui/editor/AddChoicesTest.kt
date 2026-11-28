package app.dalkak.ui.editor

import app.dalkak.BuildConfig
import app.dalkak.engine.model.MacroDoc
import app.dalkak.engine.model.MacroMetadata
import app.dalkak.engine.model.Step
import app.dalkak.engine.registry.BuildVariant
import app.dalkak.engine.registry.Kind
import app.dalkak.engine.registry.Registry
import app.dalkak.ui.components.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AddChoicesTest {
    private val root = StepList(Root.DO)
    private val titles = mapOf(
        ControlStep.If to "조건에 따라 나누기 (만약)", ControlStep.Repeat to "반복",
        ControlStep.Call to "다른 매크로 실행", ControlStep.Stop to "매크로 종료",
    )
    private fun search(query: String, target: AddTarget, variant: BuildVariant = BuildVariant.PLAY) =
        searchChoices(query, target, variant) { titles.getValue(it) }
    private fun ids(choices: List<AddChoice>) = choices.map { (it as? AddChoice.Item)?.definition?.id ?: "control:" + (it as AddChoice.Control).step }

    @Test
    fun resultsCrossSectionsAndTheCurrentSectionComesFirst() {
        val inDo = search("와이파이", AddTarget.Steps(root))
        assertEquals(Role.Do, inDo.first().role)
        assertTrue(ids(inDo).containsAll(listOf("wifi.connected", "wifi.is_connected", "settings.open_panel")))
        val roles = inDo.map { it.role }
        assertTrue(roles.dropWhile { it == Role.Do }.none { it == Role.Do })
        assertEquals(Role.When, search("와이파이", AddTarget.Triggers).first().role)
        assertEquals(Role.If, search("와이파이", AddTarget.Conditions).first().role)
    }

    @Test
    fun playVariantHidesFullOnlyItems() {
        assertFalse(ids(search("문자", AddTarget.Triggers, BuildVariant.PLAY)).any { it.startsWith("sms.") })
        assertTrue(ids(search("문자", AddTarget.Triggers, BuildVariant.FULL)).containsAll(listOf("sms.received", "sms.send")))
        assertFalse(frequentChoices(AddTarget.Triggers, BuildVariant.PLAY).isEmpty())
    }

    @Test
    fun controlStepsAreSearchableAndBlankQueryListsTheSection() {
        assertEquals("control:Repeat", ids(search("반복", AddTarget.Steps(root))).first())
        assertEquals("control:If", ids(search("if", AddTarget.Steps(root))).first())
        assertEquals("control:Stop", ids(search("종료", AddTarget.Steps(root))).first())
        val all = search("", AddTarget.Steps(root))
        assertTrue(all.filter { it.role == Role.Do }.size >= Registry.definitions.count { it.kind == Kind.ACTION && BuildVariant.PLAY in it.variants } + 4)
        assertEquals(Role.Do, all.first().role)
    }

    @Test
    fun choosingFromAnotherSectionAddsToItsOwnSection() {
        val doc = MacroDoc(MacroMetadata("sample", "Sample", "1.0.0"))
        val wifi = AddChoice.Item(Registry.find("wifi.connected", Kind.TRIGGER)!!)
        val added = doc.add(wifi, root)!!
        assertEquals(Role.When, added.role)
        assertEquals(ItemId.TriggerAt(0), added.id)
        assertEquals(listOf("wifi.connected"), added.doc.triggers.map { it.typeId })
        assertTrue(added.doc.steps.isEmpty())

        val condition = added.doc.add(AddChoice.Item(Registry.find("power.is_charging", Kind.CONDITION)!!), root)!!
        assertEquals(ItemId.ConditionAt(0), condition.id)

        val intoOnError = doc.add(AddChoice.Item(Registry.find("log", Kind.ACTION)!!), StepList(Root.ON_ERROR))!!
        assertEquals("on_error[0]", intoOnError.id.path)
        assertTrue(intoOnError.doc.steps.isEmpty())
    }

    @Test
    fun controlStepsStartWithValidShapes() {
        val doc = MacroDoc(MacroMetadata("sample", "Sample", "1.0.0"))
        assertTrue(doc.add(AddChoice.Control(ControlStep.If), root)!!.doc.steps[0] is Step.If)
        assertEquals(3L, (doc.add(AddChoice.Control(ControlStep.Repeat), root)!!.doc.steps[0] as Step.Repeat).times)
        assertTrue(doc.add(AddChoice.Control(ControlStep.Stop), root)!!.doc.steps[0] is Step.Stop)
        assertEquals(null, doc.add(AddChoice.Control(ControlStep.Stop), root.inside(0, Branch.THEN)))
    }

    @Test
    fun newItemsStartWithFirstChoiceForRequiredLists() {
        assertEquals(mapOf("mode" to "normal"), defaultParams(Registry.find("ringer.set", Kind.ACTION)!!))
        assertEquals(mapOf("enabled" to true), defaultParams(Registry.find("flashlight.set", Kind.ACTION)!!))
        assertEquals(emptyMap<String, Any?>(), defaultParams(Registry.find("notify", Kind.ACTION)!!))
    }

    @Test
    fun onlyThingsTheAppRunsAreMarkedRunnable() {
        fun runs(kind: Kind, id: String) = Registry.find(id, kind)!!.runsToday()
        assertTrue(runs(Kind.TRIGGER, "manual"))
        assertTrue(runs(Kind.TRIGGER, "wifi.connected"))
        assertTrue(runs(Kind.TRIGGER, "wifi.disconnected"))
        assertTrue(runs(Kind.TRIGGER, "notification.received"))
        assertTrue(runs(Kind.CONDITION, "battery.above"))
        assertTrue(runs(Kind.CONDITION, "wifi.is_connected"))
        assertTrue(runs(Kind.ACTION, "notify"))
        assertTrue(runs(Kind.ACTION, "wait"))
        assertTrue(runs(Kind.ACTION, "tts.speak"))
        assertTrue(runs(Kind.ACTION, "vibrate"))
        assertEquals(BuildConfig.IS_FULL, runs(Kind.ACTION, "sms.send"))
        assertEquals(BuildConfig.IS_FULL, runs(Kind.TRIGGER, "sms.received"))
        // What the editor says beside an sms item that does not run: the play build cannot ever run it.
        val send = Registry.find("sms.send", Kind.ACTION)!!
        assertEquals(if (BuildConfig.IS_FULL) null else app.dalkak.R.string.not_in_play_build, send.notRunningText())
        assertEquals(app.dalkak.R.string.not_running_yet, Registry.find("webhook", Kind.TRIGGER)!!.notRunningText())
    }

    @Test
    fun variantComesFromTheBuildFlag() {
        assertEquals(BuildVariant.PLAY, buildVariantOf(false))
        assertEquals(BuildVariant.FULL, buildVariantOf(true))
    }
}
