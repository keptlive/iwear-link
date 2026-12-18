package com.iwearlink.watch;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Pure-Java notification routing policy: per-iOS-app mute list, Quiet Hours (including overnight
 * wrap-around like 22:00 -> 07:00), incoming-call override, and pre-existing alert suppression.
 */
public final class BridgeFilter {

    public enum Decision {
        MUTED_DROP,          // app is muted by the user: ignore completely
        SILENT_LOG_ONLY,     // keep in watch inbox, do not vibrate or wake screen
        ALERT_BUZZ,          // show notification + wrist vibration
        ALERT_INCOMING_CALL  // full-screen ring UI + answer/decline buttons
    }

    private final Set<String> mutedBundleIds = new HashSet<>();
    private boolean quietHoursEnabled = false;
    private int quietStartHour = 22; // 22:00
    private int quietEndHour = 7;    // 07:00
    private boolean allowCallsInQuiet = true;

    public synchronized void setMutedApps(Set<String> bundleIds) {
        mutedBundleIds.clear();
        if (bundleIds != null) mutedBundleIds.addAll(bundleIds);
    }

    public synchronized Set<String> getMutedApps() {
        return Collections.unmodifiableSet(new HashSet<>(mutedBundleIds));
    }

    public synchronized boolean isMuted(String bundleId) {
        return bundleId != null && mutedBundleIds.contains(bundleId);
    }

    public synchronized boolean toggleMute(String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return false;
        if (mutedBundleIds.contains(bundleId)) {
            mutedBundleIds.remove(bundleId);
            return false;
        }
        mutedBundleIds.add(bundleId);
        return true;
    }

    public synchronized void setQuietHours(boolean enabled, int startHour24, int endHour24, boolean allowCalls) {
        this.quietHoursEnabled = enabled;
        this.quietStartHour = ((startHour24 % 24) + 24) % 24;
        this.quietEndHour = ((endHour24 % 24) + 24) % 24;
        this.allowCallsInQuiet = allowCalls;
    }

    public synchronized boolean isQuietHoursEnabled() { return quietHoursEnabled; }
    public synchronized int getQuietStartHour()       { return quietStartHour; }
    public synchronized int getQuietEndHour()         { return quietEndHour; }
    public synchronized boolean isAllowCallsInQuiet() { return allowCallsInQuiet; }

    /** True when `hour24` (0..23) falls inside the configured quiet window. */
    public synchronized boolean isQuietAtHour(int hour24) {
        if (!quietHoursEnabled) return false;
        int h = ((hour24 % 24) + 24) % 24;
        if (quietStartHour == quietEndHour) return true; // 24h quiet
        if (quietStartHour < quietEndHour) {
            return h >= quietStartHour && h < quietEndHour;
        }
        // Overnight wrap (e.g. 22:00 -> 07:00)
        return h >= quietStartHour || h < quietEndHour;
    }

    /** Decides how to handle a newly assembled iOS notification on the watch. */
    public synchronized Decision evaluate(AncsProtocol.NotificationEvent ev, String bundleId, int currentHour24) {
        if (ev == null) return Decision.MUTED_DROP;
        if (bundleId != null && mutedBundleIds.contains(bundleId)) {
            return Decision.MUTED_DROP;
        }
        if (ev.eventId == AncsProtocol.EVENT_MODIFIED) {
            return Decision.SILENT_LOG_ONLY;
        }
        if (ev.isIncomingCall()) {
            if (isQuietAtHour(currentHour24) && !allowCallsInQuiet) {
                return Decision.SILENT_LOG_ONLY;
            }
            return Decision.ALERT_INCOMING_CALL;
        }
        if (ev.isPreExisting() || ev.isSilent()) {
            return Decision.SILENT_LOG_ONLY;
        }
        if (isQuietAtHour(currentHour24)) {
            return Decision.SILENT_LOG_ONLY;
        }
        return Decision.ALERT_BUZZ;
    }
}
