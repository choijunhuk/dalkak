package app.dalkak.ui.editor

import app.dalkak.R
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** The text a screen shows for a string resource, read from strings.xml, so tests can check the words and not only the ids. */
object VisibleText {
    private val byName: Map<String, String> by lazy {
        val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/values/strings.xml"))
        val nodes = xml.getElementsByTagName("string")
        (0 until nodes.length).associate { i ->
            val node = nodes.item(i)
            node.attributes.getNamedItem("name").nodeValue to node.textContent.replace("\\'", "'").replace("\\\"", "\"")
        }
    }
    private val nameById: Map<Int, String> by lazy {
        R.string::class.java.fields.filter { it.type == Int::class.javaPrimitiveType }.associate { it.getInt(null) to it.name }
    }

    fun of(id: Int, vararg args: Any): String {
        val name = nameById.getValue(id)
        return String.format(Locale.KOREAN, byName.getValue(name), *args)
    }

    fun of(text: BlockText): String = of(text.id, *text.args.map { if (it is ResArg) of(it.id) else it }.toTypedArray())
}
