package bridge.phone

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ScreenPolicyTest {
    private val app = ScreenTarget("test.player","My Player")
    private val menu = listOf(Control(Operation.TAP,"Albums"), Control(Operation.TAP,"Artists"))
    private fun call(n: Any) = Proposal("choose_control",mapOf("number" to n))

    @Test fun targetMustResolveLocallyAndUniquely() {
        val text = "В приложении My Player открой Artists"
        assertEquals(ScreenTask(app,"открой Artists"),ScreenPolicy.parse(text,listOf(app)))
        assertNull(ScreenPolicy.parse(text,emptyList()))
        assertNull(ScreenPolicy.parse(text,listOf(app,app.copy(key="other"))))
        assertNull(ScreenPolicy.parse("In test.player, tap Artists",listOf(app)))
        assertNull(ScreenPolicy.parse("In My PlayerX, open Albums",listOf(app)))
        assertNull(ScreenPolicy.parse("In My Player, tap\nArtists",listOf(app)))
        assertNull(ScreenPolicy.parse("In My Player, "+ "a".repeat(320),listOf(app)))
    }

    @Test fun eachStepNeedsFreshLocalAndRemoteAuthority() {
        fun allow(pkg: String = app.key, unlocked: Boolean = true, live: Boolean = true, now: Long = 1,
                  local: Boolean = true, grant: Set<String>? = setOf(app.key)) =
            ScreenPolicy.permitted(app,pkg,unlocked,live,2,now,local,grant)
        assertTrue(allow())
        assertTrue(allow(grant=null))
        assertFalse(allow(grant=emptySet()))
        assertFalse(allow(grant=setOf("other")))
        assertFalse(allow(pkg="other"))
        assertFalse(allow(unlocked=false))
        assertFalse(allow(live=false))
        assertFalse(allow(now=2))
        assertFalse(allow(local=false))
    }

    @Test fun labelsAreDynamicAndMustStillMatch() {
        assertEquals(2,ScreenPolicy.direct("open Artists",menu))
        assertNull(ScreenPolicy.direct("tap Artists",menu + menu))
        assertNull(ScreenPolicy.direct("don't tap Artists",menu))
        assertTrue(ScreenPolicy.stable(2,menu,menu + Control(Operation.TAP,"Other")))
        assertFalse(ScreenPolicy.stable(2,menu,menu.reversed()))
        assertFalse(ScreenPolicy.stable(2,menu,menu.dropLast(1)))
        assertFalse(ScreenPolicy.stable(2,menu,menu + menu.last()))
    }

    @Test fun onlyOneValidModelChoice() {
        assertEquals(1,ScreenPolicy.choose(menu,listOf(call(1))))
        assertEquals(0,ScreenPolicy.choose(menu,listOf(call(0))))
        for (n in listOf(-1,1.1,Double.NaN,3,"2"))
            assertNull(ScreenPolicy.choose(menu,listOf(call(n))))
        assertNull(ScreenPolicy.choose(menu,listOf(call(1),call(2))))
        assertNull(ScreenPolicy.choose(menu,listOf(Proposal("set_timer",mapOf("number" to 1)))))
        assertNull(ScreenPolicy.choose(menu,listOf(Proposal("choose_control",mapOf("number" to 1,"text" to "copy")))))
        assertNull(ScreenPolicy.choose(menu + menu,listOf(call(2))))
        assertNull(call(1).validate())
    }

    @Test fun stepsBoundAndTextComesFromRequest() {
        assertEquals(listOf("open Search","type Journey"),ScreenPolicy.steps("open Search then type Journey"))
        assertEquals(listOf("open Search"),ScreenPolicy.steps("open Search"))
        assertTrue(ScreenPolicy.steps(List(7) { "tap Albums" }.joinToString(" then ")).isEmpty())
        assertTrue(ScreenPolicy.steps("type «Hello then Goodbye»").isEmpty())
        assertEquals("Journey",ScreenPolicy.literal("type Journey"))
        assertNull(ScreenPolicy.literal("use the text from the last screen"))
        assertNull(ScreenPolicy.literal("type «A» or «B»"))
    }

    @Test fun localModelSeesOnlyScreenTool() = runBlocking {
        val model = object : LocalModel {
            override suspend fun available() = true
            override suspend fun propose(text: String, allowed: Set<Capability>): List<Proposal> {
                assertEquals(setOf(Capability.CONTROL),allowed)
                assertTrue(text.contains("Artists"))
                return listOf(call(2))
            }
        }
        assertEquals(2,LocalAgent(model,model,true).selectControl("show musicians",menu,emptyList()))
    }
}
