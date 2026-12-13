// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata.drivers.caresens

internal object CareSensAirFactoryConfig {
    const val PACKED_BYTES = 446
    const val START_OFFSET = 442
    const val RECORD_INTERVAL_SECONDS = 300L
    const val MAX_SEQUENCE = 4608L // Legacy allocates 16 days of five-minute readings.

}
