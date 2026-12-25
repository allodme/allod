package net.allod.wallet.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import net.allod.wallet.Fiat
import net.allod.wallet.Wallets
import net.allod.wallet.pay.cleanText
import org.json.JSONObject

/** Rows asked for at once. A row can be several KB, and many relays refuse events above 64 KB. */
private const val PAGE = 10

/** Rows kept on disk for the next start. */
private const val KEPT = 25

/** One NIP-47 transaction, as `list_transactions` returns it. */
class Tx(val json: JSONObject) {
    val incoming get() = json.optString("type") == "incoming"
    val amountSats get() = json.optLong("amount") / 1000
    val feesMsat get() = json.optLong("fees_paid")
    val state get() = json.optString("state").ifEmpty { if (json.optLong("settled_at") > 0) "settled" else "pending" }
    val description get() = cleanText(json.optString("description").ifEmpty { json.optJSONObject("details")?.optString("description").orEmpty() }, 640).orEmpty()
    val time get() = json.optLong("settled_at").takeIf { it > 0 } ?: json.optLong("created_at")
    /** What the payer wrote: the note of a BOLT12 payment, or the comment Allod keeps with a
     * payment to a Lightning address. */
    val note: String? get() {
        val details = json.optJSONObject("details")
        val raw = json.optString("payer_note")
            .ifEmpty { details?.optString("payer_note").orEmpty() }
            .ifEmpty { json.optJSONObject("metadata")?.optString("comment").orEmpty() }
        // A BOLT12 zap's note only names a Nostr event.
        return cleanText(raw, 640)?.takeUnless { it.isEmpty() || it.startsWith("nostr:nipB1:") }
    }
    val title get() = note?.takeIf { incoming } ?: description.ifEmpty { if (incoming) "Received" else "Sent" }

    /**
     * What tells this transaction from the others in the list (the list needs each key once). The
     * wallet's own id when it has one; else what the payment is made of, as one payment is
     * not listed twice.
     */
    val key: String
        get() = json.optString("transaction_id").ifEmpty {
            listOf(json.optString("payment_hash"), time, json.optString("type"), json.optLong("amount")).joinToString(":")
        }
}

/**
 * `rows` after `kept`, without any already there or repeated: a page and the next one can overlap
 * when a payment came in between, and a list may not hold the same key twice.
 */
internal fun withoutRepeats(kept: List<Tx>, rows: List<Tx>): List<Tx> {
    val seen = kept.mapTo(HashSet()) { it.key }
    return rows.filter { seen.add(it.key) }
}

/**
 * The list after its newest page was fetched again: `first`, then what `old` had below it, so the
 * place in the list stays. When nothing of `old` is in `first`, more came in than one page holds:
 * the rest is loaded again while scrolling, rather than leaving a gap.
 */
internal fun refreshed(old: List<Tx>, first: List<Tx>): List<Tx> {
    val keys = first.mapTo(HashSet()) { it.key }
    val last = old.indexOfLast { it.key in keys }
    return if (last < 0) first else first + withoutRepeats(first, old.drop(last + 1))
}

/**
 * What was loaded of each wallet's transactions while the app runs, so that coming back from one
 * transaction's details finds the list (and the place in it) as it was left.
 */
private val loadedTxs = HashMap<String, List<Tx>>()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransactionsScreen(nav: Nav) {
    val scope = rememberCoroutineScope()
    val activeId by Wallets.activeId.collectAsState()
    val wallet = Wallets.active ?: return
    // Starts from what was loaded last time (else the first page kept on disk), refreshed once the wallet answers.
    val txs = remember(activeId) {
        mutableStateListOf<Tx>().apply {
            addAll(loadedTxs[wallet.id] ?: withoutRepeats(emptyList(), Wallets.recentTxs.value[wallet.id].orEmpty().map(::Tx)))
        }
    }
    var total by remember(activeId) { mutableStateOf<Int?>(null) }
    var loading by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    val running = remember { arrayOfNulls<Job>(1) }

    suspend fun fetch(reset: Boolean) {
        loading = true
        error = null
        try {
            val page = Wallets.tracked(wallet.id) { Wallets.client(wallet.id)!!.listTransactions(PAGE, if (reset) 0 else txs.size) }
            val arr = page.optJSONArray("transactions")
            val rows = (0 until (arr?.length() ?: 0)).map { Tx(arr!!.getJSONObject(it)) }
            val before = txs.size
            if (reset) {
                val first = withoutRepeats(emptyList(), rows)
                val all = if (rows.size >= PAGE) refreshed(txs.toList(), first) else first
                txs.clear()
                txs.addAll(all)
                Wallets.cacheTxs(wallet.id, all.take(KEPT).map { it.json })
            } else {
                txs.addAll(withoutRepeats(txs, rows))
            }
            loadedTxs[wallet.id] = txs.toList()
            total = when {
                // Nothing new further down, whatever the count says: do not keep asking.
                rows.isEmpty() || (!reset && txs.size == before) -> txs.size
                page.has("total_count") -> page.optInt("total_count")
                rows.size < PAGE -> txs.size
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message
        } finally {
            loading = false
        }
    }

    /** Loads the newest page (`reset`), in place of a load still waiting for its answer, or the next one. */
    suspend fun load(reset: Boolean) {
        while (running[0]?.isActive == true) {
            if (!reset) return
            running[0]?.cancelAndJoin()
        }
        scope.launch { fetch(reset) }.also { running[0] = it }.join()
    }

    val online = rememberOnline()
    LaunchedEffect(wallet.id, online) {
        load(true)
        Wallets.paymentEvents.collect { if (it == wallet.id) load(true) }
    }
    val nearEnd by remember(activeId) {
        derivedStateOf { (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= txs.size - 5 }
    }
    // Also once a load is done: one page may not fill the screen. Not after an error, which would
    // ask again and again; scrolling back to the end does.
    val ready = !loading && error == null
    LaunchedEffect(nearEnd, txs.size, ready) {
        if (nearEnd && txs.isNotEmpty() && (total == null || txs.size < total!!)) load(false)
    }

    AppScreen("Transactions", onBack = nav::back, actions = { OfflineIndicator(wallet.id) }) { padding ->
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { scope.launch { refreshing = true; load(true); refreshing = false } },
            // Swipe right: back to Home (the way it came, see AppNav).
            modifier = Modifier.fillMaxSize().padding(padding).swipe(onRight = nav::back),
        ) {
            if (!wallet.can("list_transactions")) {
                CenteredColumn(androidx.compose.foundation.layout.PaddingValues()) {
                    Text("This connection is not allowed to list transactions.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                return@PullToRefreshBox
            }
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                // With transactions on screen the top bar warning is enough.
                error?.takeIf { txs.isEmpty() }?.let { item { Box(Modifier.padding(16.dp)) { ErrorText(it) } } }
                if (txs.isEmpty() && !loading && error == null) {
                    item {
                        Text(
                            "No transactions yet.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(32.dp),
                        )
                    }
                }
                items(txs, key = { it.key }) { tx ->
                    TxRow(tx) { nav.go(Route.TxDetail(tx.json.toString())) }
                }
                if (loading) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TxRow(tx: Tx, onClick: () -> Unit) {
    val bip177 by net.allod.wallet.Units.bip177.collectAsState()
    val currency by Fiat.currency.collectAsState()
    val rates by Fiat.rates.collectAsState()
    val asCode by Fiat.asCode.collectAsState()
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val failed = tx.state == "failed"
        Box(
            Modifier.size(42.dp).background(
                when {
                    failed -> Tint.dangerBg
                    tx.incoming -> Tint.positiveBg
                    else -> MaterialTheme.colorScheme.surfaceVariant
                },
                CircleShape,
            ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (tx.incoming) AppIcons.ArrowDown else AppIcons.ArrowUp,
                null,
                Modifier.size(20.dp),
                tint = when {
                    failed -> Danger
                    tx.incoming -> Positive
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(tx.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val sub = buildString {
                append(relativeTime(tx.time))
                if (tx.state != "settled") append(" · ").append(tx.state.replaceFirstChar { it.uppercase() })
            }
            Text(sub, style = MaterialTheme.typography.bodyMedium, color = if (failed) Danger else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(
                if (bip177) net.allod.wallet.formatSats(tx.amountSats, if (tx.incoming) "+" else "−", bip177 = true)
                else (if (tx.incoming) "+" else "−") + net.allod.wallet.Num.integer(tx.amountSats),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = when {
                    failed -> MaterialTheme.colorScheme.onSurfaceVariant
                    tx.incoming -> Positive
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
            val fiat = remember(tx.amountSats, currency, rates, asCode) { Fiat.formatSats(tx.amountSats) }
            if (fiat != null) Text(fiat, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun TxDetailScreen(nav: Nav, raw: String) {
    val tx = remember(raw) { Tx(JSONObject(raw)) }
    val d = tx.json.optJSONObject("details") ?: JSONObject()
    fun field(k: String) = tx.json.optString(k).ifEmpty { d.optString(k) }.ifEmpty { null }
    AppScreen(if (tx.incoming) "Received" else "Sent", onBack = nav::back) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AmountDisplay(tx.amountSats, prefix = if (tx.incoming) "+" else "−")
            Section {
                DetailRow("Status", tx.state.replaceFirstChar { it.uppercase() } + (tx.json.optString("failure_reason").takeIf { it.isNotEmpty() }?.let { ": $it" } ?: ""))
                DetailRow("Date", fullTime(tx.time))
                if (tx.description.isNotEmpty()) DetailRow("Description", tx.description)
                tx.note?.takeIf { it != tx.description }?.let { DetailRow("Payer note", it) }
                if (!tx.incoming && tx.feesMsat > 0) {
                    DetailRow("Fee", if (tx.feesMsat < 1000) "${tx.feesMsat} msat" else net.allod.wallet.formatSats(tx.feesMsat / 1000))
                }
                field("payment_type")?.let { DetailRow("Type", if (it == "bolt12") "BOLT12" else if (it == "bolt11") "BOLT11" else it) }
            }
            Section {
                field("payment_hash")?.let { DetailRow("Payment hash", it, copy = true, mono = true) }
                field("preimage")?.let { DetailRow("Preimage", it, copy = true, mono = true) }
                field("invoice")?.let { DetailRow("Invoice", it, copy = true, mono = true) }
                d.optString("offer").ifEmpty { null }?.let { DetailRow("Offer", it, copy = true, mono = true) }
                field("transaction_id")?.let { DetailRow("Transaction id", it, copy = true, mono = true) }
            }
        }
    }
}
