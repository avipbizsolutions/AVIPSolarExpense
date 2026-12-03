package com.avip.expense

import android.graphics.BitmapFactory
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max

/**
 * Reads the amount printed on a bill photo, on the phone itself (no internet), to catch typing mistakes.
 * It is a check, not a judge: when the typed amount is anywhere on the bill it is fine; when the bill clearly
 * says another total the person is asked to look again, and the approver is shown both figures.
 * Handwritten or unclear bills give "not readable" and nothing is flagged.
 * Call from a background thread.
 */
object BillReader {
    /** [found] the typed amount is on the bill; [total] the bill's own total when one could be read (0 = not readable). */
    data class Result(val found: Boolean, val total: Double)

    private val number = Regex("""(?<![\d.])\d{1,3}(?:,\d{2,3})+(?:\.\d{1,2})?|(?<![\d.,])\d+(?:\.\d{1,2})?""")
    private val totalWord = Regex("""(?i)\b(grand\s*total|net\s*(amount|amt|total|payable)|total\s*(amount|amt|rs|inr|sale|value|due)?|amount\s*(paid|payable|due)?|amt|payable|sale\s*amount|bill\s*amount|rupees|rs\.?|inr|₹)""")
    private val notMoney = Regex("""(?i)(gstin|gst\s*no|phone|mobile|mob|tel|invoice\s*no|bill\s*no|receipt\s*no|txn|transaction|utr|ref|date|time|pin|vehicle|veh|km|qty|litre|ltr|volume|rate|density|nozzle|pump)""")

    fun read(path: String, typed: Double): Result? {
        if (!File(path).exists() || typed <= 0) return null
        val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, o)
            var sample = 1
            while (max(o.outWidth, o.outHeight) / (sample * 2) >= 2000) sample *= 2
            val full = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            // without the GPS stamp at the bottom of our own camera's photos (its date and coordinates are not the bill)
            val top = android.graphics.Bitmap.createBitmap(full, 0, 0, full.width, (full.height * 0.8f).toInt())
            val text = Tasks.await(rec.process(InputImage.fromBitmap(top, 0)), 20, TimeUnit.SECONDS)
            if (top !== full) full.recycle()
            val lines = text.textBlocks.flatMap { b -> b.lines.map { it.text } }
            top.recycle()
            judge(lines, typed)
        } catch (_: Throwable) {
            null
        } finally {
            rec.close()
        }
    }

    /** The reading rule, apart from the camera so it can be reasoned about: lines of text and the typed amount. */
    fun judge(lines: List<String>, typed: Double): Result {
        val all = mutableListOf<Double>()
        val totals = mutableListOf<Double>()
        var words = 0
        for ((i, line) in lines.withIndex()) {
            words += line.count { it.isLetter() }
            val nums = number.findAll(line).mapNotNull { it.value.replace(",", "").toDoubleOrNull() }.filter { it in 1.0..500000.0 }.toList()
            all += nums
            if (!totalWord.containsMatchIn(line) || notMoney.containsMatchIn(line)) continue
            // the figure on the same line as "Total", else the one on the next line (two-column bills)
            val own = nums.maxOrNull() ?: lines.getOrNull(i + 1)?.takeIf { !notMoney.containsMatchIn(it) }
                ?.let { n -> number.findAll(n).mapNotNull { it.value.replace(",", "").toDoubleOrNull() }.filter { it in 1.0..500000.0 }.maxOrNull() }
            if (own != null) totals += own
        }
        if (all.any { abs(it - typed) < 1.0 }) return Result(true, typed)
        // too little text to trust (a handwritten slip, a blurred photo): say nothing
        if (words < 12 || totals.isEmpty()) return Result(false, 0.0)
        return Result(false, totals.maxOrNull() ?: 0.0)
    }
}
