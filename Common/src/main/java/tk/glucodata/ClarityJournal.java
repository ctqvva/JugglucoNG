// SPDX-License-Identifier: GPL-3.0-or-later
package tk.glucodata;

import androidx.annotation.Keep;

/**
 * JNI entry point called from {@code net/clarity/juggluco.cpp} to read the Room Journal
 * snapshot for Dexcom Clarity {@code UserEventRecord} uploads.
 *
 * <p>Delegates to the registered {@link ClarityJournalBridge} via {@link ClarityJournalAccess}.
 * Returning {@code null} signals that the journal is disabled or unavailable so native code
 * does not treat previously uploaded Clarity events as deleted.
 */
@Keep
public final class ClarityJournal {
    private ClarityJournal() {}

    @Keep
    public static boolean isEnabled() {
        return ClarityJournalAccess.isEnabled();
    }

    @Keep
    public static String snapshot(long sinceSeconds) {
        return ClarityJournalAccess.snapshot(sinceSeconds);
    }
}
