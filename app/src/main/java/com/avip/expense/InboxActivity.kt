package com.avip.expense

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * One screen for the two things a reviewer does, one list grouped by person:
 * each person's card holds their claims and advances together, with one button.
 *  - MODE_APPROVE (approvers): "Approve all" opens a sheet with everything ticked; untick to hold back.
 *  - MODE_PAY (accounts): "Pay ₹X" opens a sheet: items ticked, Cash / UPI / Bank, reference, date.
 * Tapping an item opens its detail (ClaimActivity / AdvanceRequestsActivity) to reject or send back.
 */
class InboxActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_MODE = "mode"
        const val MODE_APPROVE = "approve"
        const val MODE_PAY = "pay"
        private const val SHOW_ALL = "all"
        private const val SHOW_CLAIMS = "claims"
        private const val SHOW_ADV = "advances"
    }

    private lateinit var mode: String
    private lateinit var body: LinearLayout
    private var swipe: androidx.swiperefreshlayout.widget.SwipeRefreshLayout? = null
    private var filter = SHOW_ALL

    private var claims = listOf<Claim>()
    private var blocked = listOf<Claim>()   // approve mode: pending claims only Atul/Rahul can approve
    private var advData: JSONObject? = null
    private var loadingClaims = false
    private var loadingAdv = false

    private val pay get() = mode == MODE_PAY
    private val claimStatus get() = if (pay) Status.APPROVED else Status.PENDING

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Lang.load(this)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_APPROVE
        val title = if (pay) tr("Payment करें", "Payments") else tr("Approve करें", "Approvals")
        val sub = if (pay) tr("किसको कितना देना है", "Who is owed what") else tr("किसका क्या approve करना है", "What is waiting for your approval")
        body = screen(title, sub,
            onRefresh = { loadAll() }, onSwipe = { swipe = it })
    }

    override fun onResume() {
        super.onResume()
        loadAll(soft = true)
    }

    private fun loadAll(soft: Boolean = false) { loadClaims(soft); loadAdvances(soft) }

    // ------------------------------------------------------------------ claims (tick several)

    private fun claimsFromCache(): List<Claim> {
        val waiting = Actions.pendingRefs(this)
        val me = Session.user(this)
        return Claim.list(Store.load(this, "team")?.optJSONArray("claims")).filter {
            if (pay) it.status == Status.APPROVED && it.paidBy == "Self" && it.id !in waiting
            else it.status == Status.PENDING && it.memberId != me?.id && me?.canDecide(it, Settings.approvalLimit(this)) == true && it.id !in waiting
        }
    }

    /** Approve mode: pending claims this approver may NOT decide (above the limit or from managers). */
    private fun blockedFromCache(): List<Claim> {
        if (pay) return emptyList()
        val waiting = Actions.pendingRefs(this)
        val me = Session.user(this)
        return Claim.list(Store.load(this, "team")?.optJSONArray("claims")).filter {
            it.status == Status.PENDING && it.memberId != me?.id && me?.canDecide(it, Settings.approvalLimit(this)) != true && it.id !in waiting
        }
    }

    private fun loadClaims(soft: Boolean = false) {
        if (loadingClaims) { swipe?.isRefreshing = false; return }
        // coming back from a claim that was just decided: the list shows it at once, from what the phone holds
        if (claims.isEmpty() || soft) claims = claimsFromCache()
        if (blocked.isEmpty() || soft) blocked = blockedFromCache()
        if (soft && Store.fetchedRecently("inbox_claims")) { render(); return }
        loadingClaims = true
        render()
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Api.call(this@InboxActivity, "teamClaims", JSONObject().put("status", claimStatus)) } }
            r.onSuccess { o ->
                // keep the full list so the claim screen can open any of them
                val keep = Store.load(this@InboxActivity, "team") ?: JSONObject()
                val merged = JSONArray(); val ids = mutableSetOf<String>()
                listOf(o.optJSONArray("claims"), keep.optJSONArray("claims")).forEachIndexed { n, a ->
                    for (i in 0 until (a?.length() ?: 0)) {
                        val x = a!!.getJSONObject(i)
                        // the fresh list is complete for the status asked: old copies with that status are out of date
                        if (n == 1 && x.optString("status") == claimStatus) continue
                        if (ids.add(x.optString("id"))) merged.put(x)
                    }
                }
                Store.save(this@InboxActivity, "team", JSONObject().put("claims", merged))
                Store.markFetched("inbox_claims")
                val me = Session.user(this@InboxActivity)
                val limit = Settings.approvalLimit(this@InboxActivity)
                val fresh = Claim.list(o.optJSONArray("claims"))
                claims = fresh.filter {
                    if (pay) it.paidBy == "Self"
                    else it.memberId != me?.id && me?.canDecide(it, limit) == true
                }
                blocked = if (pay) emptyList() else fresh.filter { it.memberId != me?.id && me?.canDecide(it, limit) != true }
                    }
            loadingClaims = false
            if (isFinishing) return@launch
            render()
            r.onFailure { showError(it) }
        }
    }

    // ------------------------------------------------------------------ advances (tap to review)

    private fun loadAdvances(soft: Boolean = false) {
        if (loadingAdv) { swipe?.isRefreshing = false; return }
        if (advData == null) advData = Store.load(this, "adv_req_team")
        if (soft && Store.fetchedRecently("inbox_adv") && advData != null) { render(); return }
        loadingAdv = true
        render()
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Api.call(this@InboxActivity, "advanceRequests", JSONObject().put("team", true)) } }
            loadingAdv = false
            if (isFinishing) return@launch
            r.onSuccess { advData = it; Store.save(this@InboxActivity, "adv_req_team", it); Store.markFetched("inbox_adv") }
            render()
            r.onFailure { showError(it) }
        }
    }

    private fun advList(): List<AdvRequest> {
        val waiting = Actions.pendingRefs(this)
        val all = AdvRequest.list(advData?.optJSONArray("requests"))
        return if (pay) all.filter { it.status == AdvRequest.APPROVED && it.id !in waiting }
            else all.filter { it.canDecide && it.id !in waiting }
    }

    // ------------------------------------------------------------------ one list, by person

    /** One thing waiting here: a claim or an advance request. */
    private class Item(val id: String, val amount: Double, val claim: Claim? = null, val adv: AdvRequest? = null) {
        val isAdv get() = adv != null
    }

    /** One person and everything of theirs waiting here. */
    private class Person(val name: String, val items: List<Item>) {
        val total get() = items.sumOf { it.amount }
        val claimN get() = items.count { !it.isAdv }
        val advN get() = items.count { it.isAdv }
    }

    private fun claimKey(c: Claim) = c.memberId.ifBlank { c.member }

    private fun people(): List<Person> {
        val all = buildList {
            if (filter != SHOW_CLAIMS) advList().forEach { add(Triple(it.key, it.member, Item(it.id, it.amount, adv = it))) }
            if (filter != SHOW_ADV) claims.forEach { add(Triple(claimKey(it), it.member, Item(it.id, it.amount, claim = it))) }
        }
        return all.groupBy { it.first }.map { (_, l) -> Person(l.first().second.ifBlank { "—" }, l.map { it.third }) }
            .sortedByDescending { it.total }
    }

    private fun history(r: AdvRequest) = AdvHistory.from(advData?.optJSONObject("history")?.optJSONObject(r.key))

    // ------------------------------------------------------------------ render

    private fun render() {
        if (!::body.isInitialized) return
        body.removeAllViews()
        if (loadingClaims || loadingAdv) body.addView(updatingBar(), lp())
        val advs = advList()
        val claimsN = claims.size
        val advN = advs.size
        // nothing on the phone yet and the lists are on their way: placeholders
        val waiting = claimsN + advN == 0 && ((loadingClaims && blocked.isEmpty()) || (loadingAdv && advData == null))
        if (!waiting && claimsN + advN > 0) {
            val persons = (claims.map { claimKey(it) } + advs.map { it.key }).toSet().size
            body.addView(summary(claims.sumOf { it.amount } + advs.sumOf { it.amount }, persons, claimsN, advN), lp().margins(this, b = 12))
        }
        val labels = linkedMapOf(SHOW_ALL to tr("सब", "All") + " (${claimsN + advN})", SHOW_CLAIMS to "Claims ($claimsN)", SHOW_ADV to "Advance ($advN)")
        body.addView(chips(labels.values.toList(), labels.getValue(filter)) { pick ->
            filter = labels.entries.firstOrNull { it.value == pick }?.key ?: SHOW_ALL
            render()
        }, lp().margins(this, b = 12))

        if (waiting) body.addView(skeleton(4))
        else {
            val list = people()
            val blockedShown = !pay && blocked.isNotEmpty() && filter != SHOW_ADV
            if (list.isEmpty() && !blockedShown && !loadingClaims && !loadingAdv) body.addView(note(
                if (pay) tr("Payment के लिए कुछ बाकी नहीं है।", "Nothing is waiting for payment.")
                else tr("Approve करने के लिए कुछ बाकी नहीं है।", "Nothing is waiting for your approval.")))
            list.forEach { p -> body.addView(personCard(p), lp().margins(this, b = 12)) }
            if (blockedShown) renderBlocked()
        }
        if (!loadingClaims && !loadingAdv) swipe?.isRefreshing = false
        body.addView(View(this), lp(MATCH, dp(20)))
    }

    private fun summary(total: Double, persons: Int, claimsN: Int, advN: Int): View = card(14) {
        addView(horizontal {
            addView(vertical {
                addView(text(if (pay) tr("कुल देना है", "Total to pay") else tr("Approval बाकी", "Waiting for approval"), 13f, Ui.MUTED, bold = true))
                addView(text(Fmt.rupees(total), 26f, Ui.TEXT, bold = true))
            }, lp(0, WRAP, 1f))
            addView(text(tr("$persons लोग", "$persons people") + "\n$claimsN claim · $advN advance", 13f, Ui.MUTED) { gravity = Gravity.END })
        })
    }

    private fun personCard(p: Person): View = card(14) {
        addView(horizontal {
            addView(text(p.name, 17f, Ui.TEXT, bold = true) { maxLines = 1 }, lp(0, WRAP, 1f).margins(context, r = 8))
            addView(text(listOfNotNull(if (p.advN > 0) "${p.advN} advance" else null, if (p.claimN > 0) "${p.claimN} claim" else null).joinToString(" · "), 13f, Ui.MUTED))
        })
        addView(View(context).apply { setBackgroundColor(Ui.LINE) }, lp(MATCH, dp(1)).margins(context, t = 10, b = 2))
        p.items.forEach { x -> addView(itemRow(x), lp()) }
        val label = when {
            pay -> tr("${Fmt.rupees(p.total)} Pay करें", "Pay ${Fmt.rupees(p.total)}")
            p.items.size == 1 -> tr("Approve करें · ", "Approve · ") + Fmt.rupees(p.total)
            else -> tr("सब Approve करें · ", "Approve all · ") + Fmt.rupees(p.total)
        }
        addView(pillButton(label, if (pay) Ui.GREEN else Ui.BRAND, heightDp = 46, iconRes = if (pay) R.drawable.ic_rupee else R.drawable.ic_check) { openSheet(p) },
            lp().margins(context, t = 10))
    }

    /** Tag that tells a claim (blue) from an advance (orange) at a glance. */
    private fun tag(isAdv: Boolean): View =
        if (isAdv) pill("Advance", 0xFFFFEBC7.toInt(), 0xFF7A3D00.toInt()) else pill("Claim", 0xFFE3EDF7.toInt(), 0xFF1F4A72.toInt())

    private fun itemTitle(x: Item) = x.claim?.category ?: x.adv?.purpose?.ifBlank { "Advance" } ?: ""

    private fun itemSub(x: Item): String {
        x.claim?.let { c -> return Fmt.date(c.date) + (if (c.description.isNotBlank()) " · " + c.description else "") }
        val r = x.adv ?: return ""
        if (!pay) return advHistoryLine(r)
        return listOfNotNull(if (r.neededBy.isNotBlank()) tr("चाहिए ", "needed ") + Fmt.date(r.neededBy) else null, r.payVia.ifBlank { null }).joinToString(" · ")
    }

    /** For approvers: what the person already holds from earlier advances. */
    private fun advHistoryLine(r: AdvRequest): String {
        val h = history(r)
        return tr("पास में ", "Holds ") + Fmt.rupees(h.balance.advanceBalance) +
            (if (h.openCount > 0) tr(" · ${h.openCount} पुराने खुले", " · ${h.openCount} still open") else tr(" · सब settled", " · all settled"))
    }

    private fun itemRow(x: Item): View = horizontal {
        setPadding(0, dp(10), 0, dp(6))
        isClickable = true
        foreground = context.ripple()
        addView(tag(x.isAdv), lp(WRAP, WRAP).margins(context, r = 10))
        addView(vertical {
            addView(text(itemTitle(x), 15f, Ui.TEXT, bold = true) { maxLines = 1 })
            val sub = itemSub(x)
            if (sub.isNotBlank()) addView(text(sub, 12.5f, Ui.MUTED) { maxLines = 2 })
            val flags = x.claim?.let { claimFlags(it) }.orEmpty()
            if (flags.isNotEmpty()) addView(text(flags.joinToString(" · "), 12f, Ui.SUN_TEXT) { maxLines = 2 })
        }, lp(0, WRAP, 1f).margins(context, r = 8))
        addView(text(Fmt.rupees(x.amount), 16f, Ui.TEXT, bold = true))
        setOnClickListener { open(x) }
    }

    /** The full claim or advance screen: reject, send back, photos, route, earlier advances. */
    private fun open(x: Item) {
        x.claim?.let { startActivity(Intent(this, ClaimActivity::class.java).putExtra(ClaimActivity.EXTRA_ID, it.id)) }
        x.adv?.let {
            startActivity(Intent(this, AdvanceRequestsActivity::class.java)
                .putExtra(AdvanceRequestsActivity.EXTRA_MODE, AdvanceRequestsActivity.MODE_DETAIL)
                .putExtra(AdvanceRequestsActivity.EXTRA_ID, it.id))
        }
    }

    /** Approve mode: claims only Atul or Rahul may decide, greyed out, tap to view. */
    private fun renderBlocked() {
        body.addView(text(tr("सिर्फ Atul / Rahul approve करेंगे", "Only Atul or Rahul can approve"), 15f, Ui.MUTED, bold = true), lp().margins(this, t = 8, b = 2))
        body.addView(text(tr("${Fmt.rupees(Settings.approvalLimit(this))} से ऊपर, या Manager के अपने claim", "Above ${Fmt.rupees(Settings.approvalLimit(this))}, or a manager's own claims"), 12.5f, Ui.MUTED), lp().margins(this, b = 8))
        blocked.forEach { c ->
            val row = claimRow(c, showMember = true, selected = null) {
                startActivity(Intent(this, ClaimActivity::class.java).putExtra(ClaimActivity.EXTRA_ID, c.id))
            }
            row.alpha = 0.5f
            body.addView(row, lp().margins(this, b = 8))
        }
    }

    // ------------------------------------------------------------------ the sheet: one person, one action

    private fun openSheet(p: Person) {
        val chosen = p.items.map { it.id }.toMutableSet()
        val accent = if (pay) Ui.GREEN else Ui.BRAND
        val sheet = BottomSheetDialog(this)
        val totalTv = text(Fmt.rupees(p.total), 24f, Ui.TEXT, bold = true)
        lateinit var go: View
        fun picked() = p.items.filter { it.id in chosen }
        fun goLabel(): String {
            val l = picked(); val sum = Fmt.rupees(l.sumOf { it.amount })
            return if (pay) tr("$sum Paid mark करें", "Mark $sum paid") else tr("${l.size} Approve करें · $sum", "Approve ${l.size} · $sum")
        }
        fun refresh() {
            totalTv.text = Fmt.rupees(picked().sumOf { it.amount })
            val g = go as LinearLayout
            (g.getChildAt(g.childCount - 1) as TextView).text = goLabel()
            go.alpha = if (chosen.isEmpty()) 0.45f else 1f
        }

        // pay: the person's own choice of Cash / UPI / Bank for an advance, when there is just one
        var via = if (pay) p.items.mapNotNull { it.adv?.payVia }.distinct().singleOrNull()?.takeIf { it in Store.PAY_VIA }.orEmpty() else ""
        var date = Fmt.today()
        val ref = input(tr("UPI / Bank reference (अगर हो)", "UPI / bank reference (if any)"))
        val remark = input(tr("Remark (अगर हो)", "Remark (optional)"))
        val dateBtn = text(tr("तारीख: ", "Date: ") + Fmt.date(date), 15f, Ui.BLUE, bold = true) { setPadding(0, dp(12), 0, dp(4)) }
        dateBtn.setOnClickListener { pickDate(date) { d -> date = d; dateBtn.text = tr("तारीख: ", "Date: ") + Fmt.date(d) } }

        go = pillButton(goLabel(), accent, heightDp = 52) {
            val l = picked()
            if (l.isEmpty()) { toast(tr("कम से कम एक चुनें", "Tick at least one")); return@pillButton }
            if (pay && via.isBlank()) { toast(tr("Cash / UPI / Bank Transfer चुनें", "Choose Cash, UPI or Bank Transfer")); return@pillButton }
            sheet.dismiss()
            if (pay) payItems(p.name, l, via, ref.text.toString().trim(), date) else approveItems(p.name, l, remark.text.toString().trim())
        }

        val box = vertical(20) {
            addView(text(if (pay) tr("${p.name} को Payment", "Pay ${p.name}") else tr("${p.name}: Approve करें", "Approve for ${p.name}"), 20f, Ui.TEXT, bold = true))
            addView(text(tr("सब पहले से चुना है। किसी को रोकना हो तो हटा दें।", "Everything is ticked. Untick anything to hold it back."), 13.5f, Ui.MUTED), lp().margins(context, t = 2, b = 12))
            addView(vertical {
                background = rounded(Color.WHITE, dpf(14f), Ui.LINE, dp(1))
                p.items.forEachIndexed { i, x ->
                    if (i > 0) addView(View(context).apply { setBackgroundColor(Ui.LINE) }, lp(MATCH, dp(1)))
                    val cb = CheckBox(context).apply {
                        isChecked = true
                        buttonTintList = ColorStateList.valueOf(accent)
                        setOnCheckedChangeListener { _, on -> if (on) chosen.add(x.id) else chosen.remove(x.id); refresh() }
                    }
                    addView(vertical {
                        setPadding(dp(6), dp(4), dp(14), dp(4))
                        isClickable = true
                        foreground = context.ripple()
                        setOnClickListener { cb.toggle() }
                        addView(horizontal {
                            addView(cb, lp(WRAP, WRAP))
                            addView(tag(x.isAdv), lp(WRAP, WRAP).margins(context, r = 8))
                            addView(text(itemTitle(x), 15f, Ui.TEXT, bold = true) { maxLines = 1 }, lp(0, WRAP, 1f).margins(context, r = 8))
                            addView(text(Fmt.rupees(x.amount), 16f, Ui.TEXT, bold = true))
                        })
                        val extra = x.adv?.let { if (pay) "" else advHistoryLine(it) } ?: x.claim?.let { claimFlags(it).joinToString(" · ") }.orEmpty()
                        if (extra.isNotBlank()) addView(text(extra, 12.5f, Ui.SUN_TEXT) {
                            background = rounded(Ui.SUN_LIGHT, dpf(8f)); setPadding(dp(10), dp(6), dp(10), dp(6))
                        }, lp().margins(context, l = 40, b = 6))
                    })
                }
            }, lp())
            addView(horizontal {
                addView(text(tr("कुल", "Total"), 15f, Ui.MUTED, bold = true), lp(0, WRAP, 1f))
                addView(totalTv)
            }, lp().margins(context, t = 12))
            if (pay) {
                addView(text(req(tr("Payment कैसे किया", "How was it paid")), 13f, Ui.MUTED, bold = true), lp().margins(context, t = 12, b = 6))
                addView(chips(Store.PAY_VIA, via) { via = it }, lp())
                addView(ref, lp().margins(context, t = 12))
                addView(dateBtn, lp())
                if (p.items.size > 1) addView(text(tr("एक payment, एक reference: चुने हुए सब Paid mark होंगे।", "One payment, one reference: everything ticked is marked paid."), 12.5f, Ui.MUTED), lp().margins(context, t = 2))
            } else {
                addView(text(tr("Reject करना है या ठीक करने वापस भेजना है? List में उस item पर tap करें।", "To reject or send back, tap that item in the list."), 12.5f, Ui.MUTED), lp().margins(context, t = 10))
                addView(remark, lp().margins(context, t = 10))
            }
            addView(go, lp().margins(context, t = 16))
            addView(text(tr("रद्द करें", "Cancel"), 15f, Ui.MUTED, bold = true) {
                gravity = Gravity.CENTER; setPadding(0, dp(12), 0, dp(6))
                setOnClickListener { sheet.dismiss() }
            }, lp())
        }
        sheet.setContentView(ScrollView(this).apply { addView(box) })
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true
        sheet.show()
    }

    // ------------------------------------------------------------------ actions

    /** After an action: what the phone holds at once, then the fresh lists. */
    private fun afterAction(messages: List<String>) {
        if (messages.isNotEmpty()) toast(messages.joinToString(" · "))
        claims = claimsFromCache(); blocked = blockedFromCache()
        render()
        loadAll()
    }

    private fun showSkipped(r: JSONObject) {
        val skipped = r.optJSONArray("skipped") ?: return
        if (skipped.length() == 0) return
        AlertDialog.Builder(this).setTitle(tr("कुछ नहीं हो सके", "Some could not be done"))
            .setMessage((0 until skipped.length()).joinToString("\n") { skipped.optString(it) })
            .setPositiveButton("OK", null).show()
    }

    /** Accounts: claims in one markPaid, then each advance (the office records each as its own advance). */
    private fun payItems(who: String, l: List<Item>, via: String, ref: String, date: String) {
        val claimIds = l.filter { !it.isAdv }.map { it.id }
        val advs = l.mapNotNull { it.adv }
        val messages = mutableListOf<String>()
        fun payAdv(i: Int) {
            if (i >= advs.size) { afterAction(messages); return }
            val r = advs[i]
            sendOrQueue(tr("Save हो रहा है…", "Saving…"), "payAdvance", JSONObject().put("requestId", r.id).put("via", via).put("ref", ref).put("date", date),
                "Pay advance · " + r.member + " · " + Fmt.rupees(r.amount), listOf(r.id)) { res ->
                if (!res.optBoolean("queued")) messages += tr("Advance ${res.optString("advanceId")} दिया", "Advance ${res.optString("advanceId")} paid")
                payAdv(i + 1)
            }
        }
        if (claimIds.isEmpty()) { payAdv(0); return }
        val sum = l.filter { !it.isAdv }.sumOf { it.amount }
        sendOrQueue(tr("Save हो रहा है…", "Saving…"), "markPaid", JSONObject().put("claimIds", JSONArray(claimIds)).put("via", via).put("ref", ref).put("date", date),
            "Paid · $who · ${claimIds.size} claim · ${Fmt.rupees(sum)}", claimIds) { r ->
            if (!r.optBoolean("queued") && r.optInt("done") > 0) messages += tr("${r.optInt("done")} claim Paid", "${r.optInt("done")} claim paid")
            showSkipped(r)
            payAdv(0)
        }
    }

    /** Approvers: the claims in one call, the advance requests in another. */
    private fun approveItems(who: String, l: List<Item>, note: String) {
        val claimIds = l.filter { !it.isAdv }.map { it.id }
        val advIds = l.filter { it.isAdv }.map { it.id }
        val messages = mutableListOf<String>()
        fun approveAdv() {
            if (advIds.isEmpty()) { afterAction(messages); return }
            val sum = l.filter { it.isAdv }.sumOf { it.amount }
            sendOrQueue(tr("Approve हो रहा है…", "Approving…"), "decideAdvance", JSONObject().put("requestIds", JSONArray(advIds)).put("approve", true).put("note", note),
                "Approve advance · $who · ${Fmt.rupees(sum)}", advIds) { r ->
                if (!r.optBoolean("queued") && r.optInt("done") > 0) messages += tr("${r.optInt("done")} advance approve", "${r.optInt("done")} advance approved")
                showSkipped(r)
                afterAction(messages)
            }
        }
        if (claimIds.isEmpty()) { approveAdv(); return }
        val sum = l.filter { !it.isAdv }.sumOf { it.amount }
        sendOrQueue(tr("Approve हो रहा है…", "Approving…"), "decide", JSONObject().put("claimIds", JSONArray(claimIds)).put("approve", true).put("note", note),
            "Approve · $who · ${claimIds.size} claim · ${Fmt.rupees(sum)}", claimIds) { r ->
            if (!r.optBoolean("queued") && r.optInt("done") > 0) messages += tr("${r.optInt("done")} claim approve", "${r.optInt("done")} claim approved")
            showSkipped(r)
            approveAdv()
        }
    }
}
