package tk.glucodata;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Callback-monitor-owned app transport evidence, not peripheral/ACL ownership.
 * A release must cancel its own pending work and detach its exact captured
 * client(s); a nulled reference or logical pause is not a detach receipt. */
final class GattApplicationQuiescence<T> {
    private static <T> Set<T> identities() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }

    private static final class Release<T> {
        final boolean ownsPause;
        final Set<T> captured = identities();
        final Set<T> pending = identities();
        final Set<T> closed = identities();
        boolean localWorkQuiesced;

        Release(boolean ownsPause) { this.ownsPause = ownsPause; }
    }

    // Remember a failed client retirement even when the driver already nulled
    // its reference. Only that client's terminal callback or a successful
    // retirement removes the uncertainty.
    private final Set<T> uncertainRetirements = identities();
    private T observedTerminalCurrent;
    private Release<T> release;

    void connectionStarting(T client) {
        if (observedTerminalCurrent == client) observedTerminalCurrent = null;
    }

    void begin(T current, boolean ownsPause) {
        var next = new Release<T>(ownsPause);
        next.captured.addAll(uncertainRetirements);
        next.pending.addAll(uncertainRetirements);
        if (current != null) {
            next.captured.add(current);
            if (current != observedTerminalCurrent) next.pending.add(current);
        }
        release = next;
    }

    void localWorkQuiesced() { if (release != null) release.localWorkQuiesced = true; }

    boolean ready(T current, boolean paused, boolean pendingConnect) {
        return release != null && release.localWorkQuiesced && paused && !pendingConnect
                && release.pending.isEmpty() && (current == null || release.captured.contains(current));
    }

    boolean ownsPauseAndEnd() {
        final boolean ownsPause = release != null && release.ownsPause;
        release = null;
        return ownsPause;
    }

    /** Observe the exact callback, before paused/stale driver dispatch guards.
     * An unrelated callback never certifies a release of another GATT. */
    boolean observe(T current, T client, boolean terminal, boolean active) {
        if (client == null) return false;
        if (current == client) {
            if (terminal) observedTerminalCurrent = client;
            else if (active) observedTerminalCurrent = null;
        }
        if (terminal) uncertainRetirements.remove(client);
        if (release == null || !release.captured.contains(client)) return false;
        if (terminal) return release.pending.remove(client);
        // A late CONNECTED for an outstanding released client is not terminal.
        if (active && !release.closed.contains(client)) return release.pending.add(client);
        return false;
    }

    /** The Android client's close() returned, or it failed. Even a successful
     * close only retires our app handle; it does not prove radio detachment. */
    boolean retired(T client, boolean closed) {
        final boolean terminal = client == observedTerminalCurrent;
        if (closed || terminal) uncertainRetirements.remove(client);
        else uncertainRetirements.add(client);
        if (release == null) return false;
        release.captured.add(client);
        if (closed) release.closed.add(client);
        return closed || terminal ? release.pending.remove(client) : release.pending.add(client);
    }
}
