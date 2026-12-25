package net.allod.wallet.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.json.JSONObject

/** The transaction list's keys: a lazy list stops with an error when two rows share one. */
class TransactionsTest {
    private fun tx(id: String? = null, hash: String = "ff", at: Long = 5, type: String = "outgoing", amount: Long = 1000) =
        Tx(JSONObject().put("payment_hash", hash).put("settled_at", at).put("type", type).put("amount", amount).apply { id?.let { put("transaction_id", it) } })

    @Test
    fun theWalletsOwnIdIsTheKey() {
        assertEquals("abc", tx(id = "abc").key)
    }

    @Test
    fun withoutAnIdTheKeyIsWhatThePaymentIsMadeOf() {
        // Sending and receiving the same hash at the same second are two payments.
        assertTrue(tx(type = "outgoing").key != tx(type = "incoming").key)
        assertTrue(tx(amount = 1000).key != tx(amount = 2000).key)
    }

    @Test
    fun aNextPageThatRepeatsRowsAddsOnlyTheNewOnes() {
        val a = tx(id = "a")
        val b = tx(id = "b")
        val c = tx(id = "c")
        // A payment came in between the two pages: b is listed again.
        assertEquals(listOf("c"), withoutRepeats(listOf(a, b), listOf(b, c)).map { it.key })
    }

    @Test
    fun aPageWithTheSamePaymentTwiceKeepsOne() {
        val rows = withoutRepeats(emptyList(), listOf(tx(), tx(), tx(hash = "ee")))
        assertEquals(2, rows.size)
        assertEquals(rows.size, rows.map { it.key }.toSet().size)
    }

    private fun rows(vararg ids: String) = ids.map { tx(id = it) }

    @Test
    fun aNewPaymentPushesNoOldOneOutOfTheList() {
        val list = refreshed(old = rows("c", "b", "a"), first = rows("d", "c"))
        assertEquals(listOf("d", "c", "b", "a"), list.map { it.key })
    }

    @Test
    fun aPaymentTheWalletNoLongerListsGoes() {
        val list = refreshed(old = rows("d", "gone", "c", "b"), first = rows("d", "c"))
        assertEquals(listOf("d", "c", "b"), list.map { it.key })
    }

    @Test
    fun moreNewPaymentsThanAPageLeaveNoGap() {
        assertEquals(listOf("z", "y"), refreshed(old = rows("b", "a"), first = rows("z", "y")).map { it.key })
    }
}
