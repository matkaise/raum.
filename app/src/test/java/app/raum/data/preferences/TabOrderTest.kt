package app.raum.data.preferences

import org.junit.Assert.assertEquals
import org.junit.Test

class TabOrderTest {
    @Test fun `without saved order the natural order stays`() {
        assertEquals(listOf("a", "b", "c"), listOf("a", "b", "c").inOrder(emptyList()) { it })
    }

    @Test fun `saved order wins and new keys go to the end`() {
        assertEquals(listOf("c", "a", "b", "d"), listOf("a", "b", "c", "d").inOrder(listOf("c", "x", "a", "b")) { it })
    }

    @Test fun `hidden keys keep their slot when the visible ones move`() {
        // „music“ ist gerade ausgeblendet; „rooms“ wird nach vorn gezogen
        val saved = listOf("overview", "music", "rooms", "scenes")
        val merged = mergeOrder(saved, listOf("overview", "rooms", "scenes"), listOf("rooms", "overview", "scenes"))
        assertEquals(listOf("rooms", "music", "overview", "scenes"), merged)
    }

    @Test fun `first reorder without saved order takes the visible order`() {
        assertEquals(listOf("b", "a", "c"), mergeOrder(emptyList(), listOf("a", "b", "c"), listOf("b", "a", "c")))
    }
}
