package app.dalkak

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test

class AppManifestTest {
    @Test
    fun appDeclaresOnlyLauncherAndRequestedPermissions() {
        val manifest = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml"))
        val permissions = manifest.getElementsByTagName("uses-permission")
        assertEquals(
            setOf("android.permission.INTERNET", "android.permission.POST_NOTIFICATIONS"),
            (0 until permissions.length).map {
                permissions.item(it).attributes.getNamedItem("android:name").nodeValue
            }.toSet(),
        )
        val application = manifest.getElementsByTagName("application").item(0).childNodes
        assertEquals(listOf("activity"), (0 until application.length).map { application.item(it).nodeName }.filterNot { it == "#text" })
        assertEquals(".MainActivity", manifest.getElementsByTagName("activity").item(0)
            .attributes.getNamedItem("android:name").nodeValue)
    }
}
