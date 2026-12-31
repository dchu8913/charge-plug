package com.chudu.chargeplug;

/**
 * Pure decision logic for the at-home rules (no Android dependencies, so it
 * can be unit-tested on a desktop JVM).
 *
 * Rules:
 *  - Auto-arm on charging only with positive at-home evidence.
 *  - Low battery: at home -> arm + power on (even if not armed).
 *    Unknown but inside a valid home-armed session with no away evidence
 *    -> power on via cloud allowed (phone WiFi may be off for hours).
 *    Away -> never power on, disarm.
 *  - High battery: only a home-armed session may cut power; away -> disarm
 *    without touching the plug.
 */
final class HomeLogic {
    enum State { HOME, AWAY, UNKNOWN }
    enum Action { POWER_ON, POWER_OFF, ARM_AND_POWER_ON, BLOCK, DISARM_ONLY, NONE }

    static final double HOME_RADIUS_M = 200;
    static final double AWAY_RADIUS_M = 600;
    static final int SCAN_MISS_AWAY = 3;

    private HomeLogic() {}

    /** Distance verdict; accuracy widens the home radius, shrinks away. */
    static State fromDistance(double distM, double accuracyM) {
        if (distM < 0) return State.UNKNOWN;
        double acc = Math.max(0, accuracyM);
        if (distM - acc <= HOME_RADIUS_M) return State.HOME;
        if (distM - acc > AWAY_RADIUS_M) return State.AWAY;
        return State.UNKNOWN;
    }

    /** Repeated scan misses only count as away together with outside location. */
    static State fromScanAndDistance(boolean scanFoundHome, int scanMisses,
                                     double distM, double accuracyM) {
        if (scanFoundHome) return State.HOME;
        State byDist = fromDistance(distM, accuracyM);
        if (byDist == State.HOME) return State.HOME;
        if (byDist == State.AWAY) return State.AWAY;
        if (scanMisses >= SCAN_MISS_AWAY && distM - Math.max(0, accuracyM) > 300) {
            return State.AWAY;
        }
        return State.UNKNOWN;
    }

    static boolean canAutoArm(State s) {
        return s == State.HOME;
    }

    static boolean canManualArm(State s) {
        return s == State.HOME;
    }

    /** Low-threshold decision. armedHomeSession = valid home-armed session. */
    static Action lowBattery(State s, boolean armed, boolean armedHomeSession) {
        switch (s) {
            case HOME:
                return armed ? Action.POWER_ON : Action.ARM_AND_POWER_ON;
            case AWAY:
                return armed ? Action.DISARM_ONLY : Action.BLOCK;
            default: // UNKNOWN
                if (armed && armedHomeSession) return Action.POWER_ON;
                return Action.BLOCK;
        }
    }

    /** High-threshold decision. Only home sessions may cut power. */
    static Action highBattery(State s, boolean armed, boolean armedHomeSession) {
        if (!armed) return Action.NONE;
        switch (s) {
            case AWAY:
                return Action.DISARM_ONLY;
            case HOME:
                return armedHomeSession ? Action.POWER_OFF : Action.BLOCK;
            default: // UNKNOWN
                return armedHomeSession ? Action.POWER_OFF : Action.BLOCK;
        }
    }
}
