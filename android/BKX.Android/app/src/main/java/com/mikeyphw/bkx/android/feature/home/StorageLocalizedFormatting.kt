package com.mikeyphw.bkx.android.feature.home

import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale

/** Locale affects only display; no formatted value participates in route identity or filtering. */
internal class StorageLocalizedFormatting(private val locale: Locale) {
    fun number(value: Number): String = NumberFormat.getIntegerInstance(locale).format(value)
    fun time(value: Long): String = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(value))
    fun bytes(value: Long): String {
        val units = arrayOf("B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
        var scaled = value.toDouble()
        var unit = 0
        while (scaled >= 1024 && unit < units.lastIndex) { scaled /= 1024; unit++ }
        val amount = if (unit == 0) number(value) else NumberFormat.getNumberInstance(locale).apply {
            minimumFractionDigits = 1
            maximumFractionDigits = 1
        }.format(scaled)
        return "$amount ${units[unit]}"
    }
}
