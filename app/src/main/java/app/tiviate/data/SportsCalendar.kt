package app.tiviate.data

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Local calendar boundaries, including 23/25-hour DST days. */
internal object SportsCalendar {
    const val ARCHIVE = "ARCHIVE"
    fun start(now: Long, offset: Int, zone: TimeZone = TimeZone.getDefault()): Long =
        Calendar.getInstance(zone).run {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_MONTH, offset)
            timeInMillis
        }
    fun date(now: Long, zone: TimeZone = TimeZone.getDefault()): String =
        SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = zone }.format(Date(now))
    private fun parser() = SimpleDateFormat("yyyyMMdd", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC"); isLenient = false
    }
    fun day(anchor: String, offset: Int): String {
        val format = parser()
        return format.format(Date(start(requireNotNull(format.parse(anchor)).time, offset, format.timeZone)))
    }
    fun label(anchor: String, offset: Int): String =
        SimpleDateFormat("EEE, dd.MM", Locale.getDefault()).apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(requireNotNull(parser().parse(day(anchor, offset))))
    fun offsets(past: Int, future: Int) = (listOf(0, -1, 1) +
        (2..maxOf(past, future)).flatMap { listOf(-it, it) }).filter { it in -past..future }
}
