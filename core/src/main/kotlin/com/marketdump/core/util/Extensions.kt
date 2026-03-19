package com.marketdump.core.util

import java.util.Locale
import kotlinx.datetime.Instant

/**
 * Returns the trimmed value or `null` when it is blank.
 */
fun String?.nullIfBlank(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

/**
 * Formats an instant using the default ISO-8601 representation.
 */
fun Instant.toIsoString(): String = toString()

/**
 * Formats a double as a percentage string with a fixed number of fraction digits.
 */
fun Double.toPercentString(fractionDigits: Int = 2): String =
    "%.${fractionDigits}f%%".format(Locale.US, this)
