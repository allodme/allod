package net.allod.wallet.pay

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Record
import org.xbill.DNS.Type

/**
 * Live DNS: runs only with `ALLOD_BIP353_LIVE=1`, as it needs the internet.
 */
class Bip353NetworkTest {
    private val live = System.getenv("ALLOD_BIP353_LIVE") == "1"

    @Test
    fun resolvesSignedRecord() = runBlocking {
        assumeTrue(live)
        val r = Bip353Resolver().resolve(HumanName.parse("₿matt@mattcorallo.com")!!)
        assertTrue(r is Bip353Result.Found)
        val target = PaymentResolver(Bip353Resolver()).resolve("₿matt@mattcorallo.com")
        assertTrue(target is PayTarget.Offer)
        assertTrue(target.dnssec)
        assertEquals("₿matt@mattcorallo.com", target.recipient)
    }

    @Test
    fun missingRecordIsNotFound() = runBlocking {
        assumeTrue(live)
        assertEquals(Bip353Result.NotFound, Bip353Resolver().resolve(HumanName.parse("nobody-here@mattcorallo.com")!!))
    }

    /** BIP-353 forbids SHA-1 signatures: zones signed only with them count as unsigned. */
    @Test
    fun sha1SignaturesAreNotTrusted() {
        assumeTrue(live)
        fun secure(name: String): Boolean {
            val query = Message.newQuery(Record.newRecord(Name.fromString(name), Type.A, DClass.IN))
            return Bip353Resolver().resolver().send(query).header.getFlag(Flags.AD.toInt())
        }
        assertFalse("RSASHA1", secure("secure.d2a5n1.rootcanary.net."))
        assertFalse("RSASHA1-NSEC3-SHA1", secure("secure.d2a7n3.rootcanary.net."))
        assertTrue("RSASHA256", secure("secure.d2a8n1.rootcanary.net."))
    }
}
