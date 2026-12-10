package com.hrbridge

/**
 * The only source family that depends on a companion app: these bands stream heart rate to a
 * third-party client only after the user opens "Share heart rate" in Google Health (SPEC.md §2.6).
 */
object GoogleHealth {
    /** Google Health's application id; must also stay in `<queries>` in AndroidManifest.xml. */
    const val PACKAGE = "com.fitbit.FitbitMobile"

    fun managesSource(deviceName: String?): Boolean =
        deviceName?.contains("fitbit", ignoreCase = true) == true
}
