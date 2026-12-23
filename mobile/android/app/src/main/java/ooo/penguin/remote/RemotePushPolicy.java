package ooo.penguin.remote;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** The same delivery decisions are used by the WebView fallback and the FCM receiver. */
final class RemotePushPolicy {
    private RemotePushPolicy() {}

    enum BindingStatus {
        CURRENT, ACCOUNT_LOST, BINDING_LOST, UNAVAILABLE
    }

    /** Compare only the account session cookie, never persist the raw cookie header. */
    static String sessionFingerprint(String cookieHeader) {
        if (cookieHeader == null) return null;
        for (String cookie : cookieHeader.split(";")) {
            int separator = cookie.indexOf('=');
            if (separator < 0 || !cookie.substring(0, separator).trim().equals("relay_session")) continue;
            String value = cookie.substring(separator + 1).trim();
            if (value.isEmpty()) return null;
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
                StringBuilder hex = new StringBuilder(digest.length * 2);
                for (byte b : digest) {
                    hex.append(Character.forDigit((b & 0xff) >>> 4, 16));
                    hex.append(Character.forDigit(b & 0x0f, 16));
                }
                return hex.toString();
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        return null;
    }

    static BindingStatus bindingStatus(int status, String expectedBinding, String returnedBinding) {
        if (status == 401) return BindingStatus.ACCOUNT_LOST;
        if (status == 404) return BindingStatus.BINDING_LOST;
        if (status != 200 || returnedBinding == null || returnedBinding.trim().isEmpty()) return BindingStatus.UNAVAILABLE;
        return returnedBinding.equals(expectedBinding) ? BindingStatus.CURRENT : BindingStatus.BINDING_LOST;
    }

    static boolean confirmedBinding(boolean serverEnabled, boolean tokenInvalid, long leaseExpiresAt, long now) {
        return serverEnabled && !tokenInvalid && leaseExpiresAt > now;
    }

    static boolean canReceive(
            boolean authenticated, boolean enabled, boolean bindingAuthorized, boolean notificationsAllowed,
            String account, String binding, String messageBinding, String token, String registeredToken,
            long leaseExpiresAt, long now) {
        return authenticated && enabled && bindingAuthorized && notificationsAllowed && leaseExpiresAt > now
                && account != null && !account.trim().isEmpty()
                && binding != null && !binding.trim().isEmpty() && binding.equals(messageBinding)
                && token != null && !token.trim().isEmpty() && token.equals(registeredToken);
    }

    static boolean shouldDisplaySystemNotification(boolean activityResumed, boolean windowFocused) {
        return !activityResumed || !windowFocused;
    }

    static boolean shouldDisplayLocalNotification(boolean activityResumed, boolean windowFocused, boolean pushReady) {
        return !pushReady && shouldDisplaySystemNotification(activityResumed, windowFocused);
    }
}
