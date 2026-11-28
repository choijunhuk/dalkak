package app.dalkak.market

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarketQueriesTest {
    @Test
    fun postgrestSyntaxAndIlikeWildcardsAreTakenOutOfTheSearch() {
        assertEquals("abc", MarketQueries.cleanSearch("a*b,c"))
        assertEquals("ab", MarketQueries.cleanSearch("(a)(b)"))
        assertEquals("abc", MarketQueries.cleanSearch("a.b:c"))
        assertEquals("abc", MarketQueries.cleanSearch("a%b_c\\"))
        assertEquals("ab", MarketQueries.cleanSearch("a\"b"))
        // Every listed character, together.
        assertEquals("", MarketQueries.cleanSearch("*,().:%_\\"))
        assertEquals("입금 알림", MarketQueries.cleanSearch("  입금   알림 "))
        assertEquals(MarketQueries.MAX_SEARCH, MarketQueries.cleanSearch("a".repeat(500)).length)
        assertEquals("", MarketQueries.cleanSearch("\u0000\n"))
    }

    @Test
    fun theSearchGoesInEncodedAndNothingOfItCanAddAFilter() {
        val path = MarketQueries.list("a b&order=x,or=(z)*", isFullBuild = true, offset = 0)
        // `&`, `=` and spaces of the term are encoded; the commas and parentheses left are the query's own.
        assertTrue(path, path.contains("or=(title.ilike.*a%20b%26order%3Dxor%3Dz*,summary.ilike.*a%20b%26order%3Dxor%3Dz*)"))
        assertEquals(1, Regex("&or=").findAll(path).count())
        assertEquals(1, Regex("&order=").findAll(path).count())
        val korean = MarketQueries.list("입금", true, 0)
        assertTrue(korean, korean.contains("title.ilike.*%EC%9E%85%EA%B8%88*"))
    }

    @Test
    fun aSearchThatIsEmptyAfterCleaningAddsNoFilter() {
        assertFalse(MarketQueries.list("*(),", true, 0).contains("ilike"))
        assertFalse(MarketQueries.list("", true, 0).contains("ilike"))
    }

    @Test
    fun thePlayBuildSeesVariantAnyOnlyAndTheFullBuildSeesAll() {
        assertTrue(MarketQueries.list("", isFullBuild = false, offset = 0).contains("&variant=eq.any"))
        assertFalse(MarketQueries.list("", isFullBuild = true, offset = 0).contains("variant=eq"))
        // The filter stays with a search.
        assertTrue(MarketQueries.list("x", false, 0).contains("variant=eq.any"))
    }

    @Test
    fun theListIsRetainedInstallsDescendingFiftyAtATimeWithoutYaml() {
        val path = MarketQueries.list("", true, 100)
        assertTrue(path, path.startsWith("/rest/v1/macros?select=id,slug,title,summary,published_version,variant,retained_installs,macro_versions(version,facts)"))
        assertTrue(path.contains("order=retained_installs.desc,id.asc"))
        assertTrue(path.contains("limit=50"))
        assertTrue(path.contains("offset=100"))
        assertFalse(path.contains("yaml"))
        assertTrue(MarketQueries.list("", true, -5).contains("offset=0"))
    }

    @Test
    fun idsAndVersionsAreCheckedBeforeTheyGoInAPath() {
        val id = "11111111-1111-1111-1111-111111111111"
        assertEquals(
            "/rest/v1/macro_versions?macro_id=eq.$id&version=eq.1.2.0&select=yaml,yaml_sha256,facts,min_app_version,changelog",
            MarketQueries.version(id, "1.2.0"),
        )
        assertNull(MarketQueries.version("$id&select=owner", "1.0.0"))
        assertNull(MarketQueries.version(id, "1.0.0&x=y"))
        assertNull(MarketQueries.macro("x"))
    }
}
