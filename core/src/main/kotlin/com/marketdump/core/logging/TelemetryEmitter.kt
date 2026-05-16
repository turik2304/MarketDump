package com.marketdump.core.logging

import com.marketdump.core.model.telemetry.Severity

/**
 * Thin interface so non-app modules can emit structured telemetry events through
 * the `core` boundary without depending on `app`'s [com.marketdump.app.logging.TelemetryEventLogger]
 * concretely. The app-layer implementation is the canonical sink (logstash markers
 * + ring buffer + DB persistence on the drained scope).
 *
 * Strategy / collectors / providers take a nullable [TelemetryEmitter] for tests that
 * don't care about telemetry.
 */
interface TelemetryEmitter {
    fun event(
        eventType: String,
        severity: Severity,
        message: String,
        attrs: Map<String, String> = emptyMap(),
        throwable: Throwable? = null,
        sampleRate: Int = 1,
    )
}
