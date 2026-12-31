package com.chudu.chargeplug;

/**
 * Pure state machine for in-app Xiaomi QR login (no Android dependencies,
 * desktop-testable). The QR image itself is issued by Xiaomi's account
 * service; the app only displays it and polls the long-polling endpoint.
 */
final class LoginLogic {
    enum State {
        IDLE, FETCHING_QR, WAITING_SCAN, CONFIRMED, FETCHING_DEVICES,
        CHOOSING_DEVICE, SAVED, EXPIRED, ERROR, CANCELLED
    }

    enum PollOutcome { PENDING, CONFIRMED, EXPIRED, FAILED }

    private LoginLogic() {}

    /** Legal transitions; terminal states may restart to FETCHING_QR/IDLE. */
    static boolean canTransition(State from, State to) {
        if (from == to) return from == State.WAITING_SCAN || from == State.IDLE;
        switch (from) {
            case IDLE:
                return to == State.FETCHING_QR;
            case FETCHING_QR:
                return to == State.WAITING_SCAN || to == State.ERROR
                        || to == State.CANCELLED;
            case WAITING_SCAN:
                return to == State.CONFIRMED || to == State.EXPIRED
                        || to == State.ERROR || to == State.CANCELLED
                        || to == State.FETCHING_QR; // refresh QR
            case CONFIRMED:
                return to == State.FETCHING_DEVICES || to == State.ERROR
                        || to == State.CANCELLED;
            case FETCHING_DEVICES:
                return to == State.CHOOSING_DEVICE || to == State.ERROR
                        || to == State.CANCELLED;
            case CHOOSING_DEVICE:
                return to == State.SAVED || to == State.ERROR
                        || to == State.CANCELLED || to == State.FETCHING_QR;
            case SAVED:
            case EXPIRED:
            case ERROR:
            case CANCELLED:
                return to == State.IDLE || to == State.FETCHING_QR;
            default:
                return false;
        }
    }

    /**
     * Decide one long-poll response. hasAuth = userId+ssecurity+location all
     * present; code = server code (0/70016/absent means still pending).
     */
    static PollOutcome pollOutcome(boolean hasAuth, int code, boolean hasCode,
                                   long nowMs, long deadlineMs) {
        if (hasAuth) return PollOutcome.CONFIRMED;
        if (nowMs >= deadlineMs) return PollOutcome.EXPIRED;
        if (!hasCode || code == 0 || code == 70016) return PollOutcome.PENDING;
        return PollOutcome.FAILED;
    }

    static boolean isSupportedPlug(String model) {
        return "cuco.plug.v3".equals(model);
    }

    /** User-facing status line for each state (no credentials, ever). */
    static String statusText(State s) {
        switch (s) {
            case FETCHING_QR: return "正在生成登录二维码…";
            case WAITING_SCAN: return "请用米家 App 扫一扫扫描并确认登录（约 2 分钟内有效）";
            case CONFIRMED: return "登录成功，正在读取设备列表…";
            case FETCHING_DEVICES: return "正在读取米家设备列表…";
            case CHOOSING_DEVICE: return "请选择手机充电用的插座";
            case SAVED: return "配置已保存";
            case EXPIRED: return "二维码已过期，请点「刷新二维码」重新生成";
            case CANCELLED: return "已取消登录";
            case ERROR: return "登录失败，请重试";
            default: return "";
        }
    }
}
