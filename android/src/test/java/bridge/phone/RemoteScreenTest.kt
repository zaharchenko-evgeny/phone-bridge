package bridge.phone

import org.junit.Assert.*
import org.junit.Test

class RemoteScreenTest {
    private fun act(vararg actions: Map<String, Any?>, extra: Map<String, Any?> = emptyMap()) =
        RemoteRequest.parse("act_on_screen", mapOf("app" to "Chat", "view" to "ab12", "actions" to actions.toList()) + extra)

    @Test fun readsEveryAction() {
        val request = act(mapOf("action" to "tap", "element" to 3), mapOf("action" to "tap", "x" to 10, "y" to 20.0),
            mapOf("action" to "type", "element" to 1L, "text" to "Привет\nмир", "submit" to true),
            mapOf("action" to "scroll", "direction" to "down"), mapOf("action" to "swipe", "x" to 1, "y" to 2, "to_x" to 3, "to_y" to 4),
            mapOf("action" to "back"), mapOf("action" to "wait", "seconds" to 2))!!
        assertEquals(listOf(RemoteAction.Tap(3), RemoteAction.TapAt(10, 20), RemoteAction.Type(1, "Привет\nмир", true),
            RemoteAction.Scroll(null, true), RemoteAction.Swipe(1, 2, 3, 4), RemoteAction.Back, RemoteAction.Wait(2)), request.actions)
        assertFalse(request.screenshot)
        assertTrue(act(mapOf("action" to "back"), extra = mapOf("screenshot" to true))!!.screenshot)
    }

    @Test fun viewTakesAScreenshotUnlessToldOtherwise() {
        assertTrue(RemoteRequest.parse("view_screen", mapOf("app" to " Chat "))!!.let { it.screenshot && it.app == "Chat" })
        assertFalse(RemoteRequest.parse("view_screen", mapOf("app" to "Chat", "screenshot" to false))!!.screenshot)
        assertNull(RemoteRequest.parse("view_screen", emptyMap())!!.app)
        for (bad in listOf(mapOf("app" to ""), mapOf("app" to 1), mapOf("screenshot" to "yes"), mapOf("app" to "Chat", "package" to "x")))
            assertNull(RemoteRequest.parse("view_screen", bad))
        assertNull(RemoteRequest.parse("shell", mapOf("app" to "Chat")))
    }

    @Test fun rejectsTheWholeRequestForOneBadAction() {
        val good = mapOf("action" to "back")
        for (bad in listOf(mapOf("action" to "shell"), mapOf("action" to "tap"), mapOf("action" to "tap", "element" to 0),
            mapOf("action" to "tap", "element" to 1.5), mapOf("action" to "tap", "element" to 1, "x" to 1, "y" to 1),
            mapOf("action" to "tap", "x" to -1, "y" to 1), mapOf("action" to "tap", "x" to Double.NaN, "y" to 1),
            mapOf("action" to "type", "element" to 1), mapOf("action" to "type", "element" to 1, "text" to "a\u0000"),
            mapOf("action" to "type", "element" to 1, "text" to "a".repeat(1001)), mapOf("action" to "scroll", "direction" to "left"),
            mapOf("action" to "wait", "seconds" to 60), mapOf("action" to "back", "component" to "x")))
            assertNull("$bad", act(good, bad))
        assertNull(act())
        assertNull(act(*Array(11) { good }))
        assertNull(RemoteRequest.parse("act_on_screen", mapOf("app" to "Chat", "actions" to listOf(good))))
        assertNull(RemoteRequest.parse("act_on_screen", mapOf("view" to "a", "actions" to listOf(good))))
    }

    @Test fun pictureCoordinatesLandOnTheSamePlaceOfTheScreen() {
        val space = ViewSpace(Box(0, 0, 1080, 2400))
        assertEquals(576 to 1280, space.width to space.height)
        for (b in listOf(Box(0, 0, 100, 100), Box(500, 1200, 620, 1300), Box(1000, 2340, 1080, 2400))) {
            val (x, y) = space.center(b)
            val (sx, sy) = space.toScreen(x, y)!!
            assertTrue("$b", b.contains(sx, sy))
        }
        assertNull(space.toScreen(576, 10)); assertNull(space.toScreen(10, 1280)); assertNull(space.toScreen(-1, 0))
        assertNotNull(space.toScreen(575, 1279))
        // Split screen: the window starts lower and is small enough to keep its size.
        val half = ViewSpace(Box(0, 1200, 1080, 2400))
        assertEquals(1080 to 1200, half.width to half.height)
        assertEquals(10.5f to 1220.5f, half.toScreen(10, 20))
    }

    @Test fun smallestElementUnderAPointWins() {
        val row = ViewElement("Row", "", false, listOf("tap"), Box(0, 0, 100, 100))
        val button = ViewElement("Delete", "Button", false, listOf("tap"), Box(60, 0, 100, 40))
        assertEquals("Delete", listOf(row, button).under(70f, 10f)?.name)
        assertEquals("Row", listOf(row, button).under(10f, 10f)?.name)
        assertNull(listOf(row, button).under(100f, 100f))
        assertNull(listOf(row.copy(can = listOf("scroll"))).under(10f, 10f))
    }

    @Test fun scrollingReportsWhatPassedBy() {
        fun page(vararg names: String) = Observation(names.map { Control(Operation.TAP, it) }, listOf("Restaurants"))
        val first = page("Sushi One"); val last = page("Roll House")
        assertEquals(listOf("Pizza Due", "Wok"), RemoteReport.passed(listOf(page("Sushi One", "Pizza Due"), page("Pizza Due", "Wok"), last), first, last))
        assertTrue(RemoteReport.passed(emptyList(), first, last).isEmpty())
        val many = RemoteReport.passed(List(100) { page("$it" + "x".repeat(150)) }, first, last)
        assertTrue(many.size in 10..50)
    }

    @Test fun longScreensAreShortenedWithoutRenumbering() {
        val space = ViewSpace(Box(0, 0, 1080, 2400))
        val small = RemoteReport.view("Chat", "v", space, listOf(ViewElement("Send", "Button", true, listOf("tap"), Box(0, 0, 10, 10))), listOf("Hi"))
        assertEquals(listOf(mapOf("n" to 1, "name" to "Send", "kind" to "Button", "can" to listOf("tap"), "on" to true, "at" to listOf(2, 2))), small["elements"])
        assertNull(small["shortened"])
        val big = RemoteReport.view("Chat", "v", space, List(80) { ViewElement("x".repeat(150), "", false, listOf("tap"), Box(0, 0, 10, 10)) } +
            ViewElement("ok", "", false, listOf("tap"), Box(0, 0, 10, 10)), List(80) { "y".repeat(160) })
        assertEquals(true, big["shortened"])
        assertEquals(81, (big["elements"] as List<*>).last().let { (it as Map<*, *>)["n"] })
        assertTrue((big["text"] as List<*>).isNotEmpty())
        assertTrue(big.toString().length < 12000)
    }
}
