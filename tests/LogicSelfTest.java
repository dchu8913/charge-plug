package com.chudu.chargeplug;

/**
 * Desktop self-test for the pure logic classes (no Android needed):
 *   javac -d out app/src/com/chudu/chargeplug/HomeLogic.java \
 *       app/src/com/chudu/chargeplug/LoginLogic.java tests/LogicSelfTest.java
 *   java -cp out com.chudu.chargeplug.LogicSelfTest
 * Exits non-zero on the first failed check.
 */
public final class LogicSelfTest {
    private static int passed = 0;

    private static void check(boolean cond, String name) {
        if (!cond) throw new AssertionError("FAILED: " + name);
        passed++;
    }

    public static void main(String[] args) {
        // ---- HomeLogic: distance verdicts (6) ----
        check(HomeLogic.fromDistance(50, 10) == HomeLogic.State.HOME, "dist home");
        check(HomeLogic.fromDistance(250, 100) == HomeLogic.State.HOME, "dist acc home");
        check(HomeLogic.fromDistance(1000, 50) == HomeLogic.State.AWAY, "dist away");
        check(HomeLogic.fromDistance(400, 50) == HomeLogic.State.UNKNOWN, "dist unknown");
        check(HomeLogic.fromDistance(-1, 0) == HomeLogic.State.UNKNOWN, "dist none");
        check(HomeLogic.fromDistance(700, 200) == HomeLogic.State.UNKNOWN, "dist acc away guard");
        // ---- HomeLogic: scan + distance (4) ----
        check(HomeLogic.fromScanAndDistance(true, 0, 5000, 10) == HomeLogic.State.HOME, "scan found");
        check(HomeLogic.fromScanAndDistance(false, 3, 500, 10) == HomeLogic.State.AWAY, "scan miss away");
        check(HomeLogic.fromScanAndDistance(false, 1, 500, 10) == HomeLogic.State.UNKNOWN, "scan miss once");
        check(HomeLogic.fromScanAndDistance(false, 5, 100, 10) == HomeLogic.State.HOME, "scan miss but near");
        // ---- HomeLogic: arming (2) ----
        check(HomeLogic.canAutoArm(HomeLogic.State.HOME)
                && !HomeLogic.canAutoArm(HomeLogic.State.AWAY)
                && !HomeLogic.canAutoArm(HomeLogic.State.UNKNOWN), "auto arm home only");
        check(HomeLogic.canManualArm(HomeLogic.State.HOME)
                && !HomeLogic.canManualArm(HomeLogic.State.UNKNOWN), "manual arm home only");
        // ---- HomeLogic: low battery (6) ----
        check(HomeLogic.lowBattery(HomeLogic.State.HOME, false, false)
                == HomeLogic.Action.ARM_AND_POWER_ON, "low home unarmed");
        check(HomeLogic.lowBattery(HomeLogic.State.HOME, true, true)
                == HomeLogic.Action.POWER_ON, "low home armed");
        check(HomeLogic.lowBattery(HomeLogic.State.AWAY, true, true)
                == HomeLogic.Action.DISARM_ONLY, "low away armed");
        check(HomeLogic.lowBattery(HomeLogic.State.AWAY, false, false)
                == HomeLogic.Action.BLOCK, "low away unarmed");
        check(HomeLogic.lowBattery(HomeLogic.State.UNKNOWN, true, true)
                == HomeLogic.Action.POWER_ON, "low unknown home session cloud on");
        check(HomeLogic.lowBattery(HomeLogic.State.UNKNOWN, true, false)
                == HomeLogic.Action.BLOCK, "low unknown no session");
        // ---- HomeLogic: high battery (6) ----
        check(HomeLogic.highBattery(HomeLogic.State.HOME, true, true)
                == HomeLogic.Action.POWER_OFF, "high home session off");
        check(HomeLogic.highBattery(HomeLogic.State.UNKNOWN, true, true)
                == HomeLogic.Action.POWER_OFF, "high unknown home session off");
        check(HomeLogic.highBattery(HomeLogic.State.AWAY, true, true)
                == HomeLogic.Action.DISARM_ONLY, "high away disarm only");
        check(HomeLogic.highBattery(HomeLogic.State.HOME, false, false)
                == HomeLogic.Action.NONE, "high unarmed none");
        check(HomeLogic.highBattery(HomeLogic.State.HOME, true, false)
                == HomeLogic.Action.BLOCK, "high no home session block");
        check(HomeLogic.highBattery(HomeLogic.State.UNKNOWN, false, false)
                == HomeLogic.Action.NONE, "high unknown unarmed none");
        int homeCount = passed;
        System.out.println("HomeLogic: " + homeCount + "/24 passed");

        // ---- LoginLogic: transitions ----
        check(LoginLogic.canTransition(LoginLogic.State.IDLE,
                LoginLogic.State.FETCHING_QR), "login idle->fetch");
        check(LoginLogic.canTransition(LoginLogic.State.FETCHING_QR,
                LoginLogic.State.WAITING_SCAN), "login fetch->wait");
        check(LoginLogic.canTransition(LoginLogic.State.WAITING_SCAN,
                LoginLogic.State.CONFIRMED), "login wait->confirmed");
        check(LoginLogic.canTransition(LoginLogic.State.WAITING_SCAN,
                LoginLogic.State.EXPIRED), "login wait->expired");
        check(LoginLogic.canTransition(LoginLogic.State.WAITING_SCAN,
                LoginLogic.State.FETCHING_QR), "login refresh qr");
        check(LoginLogic.canTransition(LoginLogic.State.CONFIRMED,
                LoginLogic.State.FETCHING_DEVICES), "login confirmed->devices");
        check(LoginLogic.canTransition(LoginLogic.State.FETCHING_DEVICES,
                LoginLogic.State.CHOOSING_DEVICE), "login devices->choose");
        check(LoginLogic.canTransition(LoginLogic.State.CHOOSING_DEVICE,
                LoginLogic.State.SAVED), "login choose->saved");
        check(LoginLogic.canTransition(LoginLogic.State.EXPIRED,
                LoginLogic.State.FETCHING_QR), "login expired restart");
        check(LoginLogic.canTransition(LoginLogic.State.ERROR,
                LoginLogic.State.FETCHING_QR), "login error restart");
        check(!LoginLogic.canTransition(LoginLogic.State.IDLE,
                LoginLogic.State.SAVED), "login idle-/->saved");
        check(!LoginLogic.canTransition(LoginLogic.State.WAITING_SCAN,
                LoginLogic.State.SAVED), "login wait-/->saved");
        check(!LoginLogic.canTransition(LoginLogic.State.SAVED,
                LoginLogic.State.WAITING_SCAN), "login saved-/->wait");
        check(LoginLogic.canTransition(LoginLogic.State.WAITING_SCAN,
                LoginLogic.State.CANCELLED), "login cancel");
        // ---- LoginLogic: poll outcomes ----
        check(LoginLogic.pollOutcome(true, 0, true, 0, 1000)
                == LoginLogic.PollOutcome.CONFIRMED, "poll auth");
        check(LoginLogic.pollOutcome(true, 0, true, 2000, 1000)
                == LoginLogic.PollOutcome.CONFIRMED, "poll auth beats deadline");
        check(LoginLogic.pollOutcome(false, 70016, true, 0, 1000)
                == LoginLogic.PollOutcome.PENDING, "poll pending 70016");
        check(LoginLogic.pollOutcome(false, 0, false, 0, 1000)
                == LoginLogic.PollOutcome.PENDING, "poll pending no code");
        check(LoginLogic.pollOutcome(false, 70016, true, 1000, 1000)
                == LoginLogic.PollOutcome.EXPIRED, "poll expired at deadline");
        check(LoginLogic.pollOutcome(false, 12345, true, 0, 1000)
                == LoginLogic.PollOutcome.FAILED, "poll failed code");
        // ---- LoginLogic: model + text ----
        check(LoginLogic.isSupportedPlug("cuco.plug.v3"), "model supported");
        check(!LoginLogic.isSupportedPlug("cuco.plug.v2"), "model unsupported");
        check(!LoginLogic.isSupportedPlug(""), "model empty");
        check(LoginLogic.statusText(LoginLogic.State.EXPIRED).contains("过期"),
                "expired text");
        System.out.println("LoginLogic: " + (passed - homeCount) + " passed");
        System.out.println("ALL " + passed + " CHECKS PASSED");
    }
}
