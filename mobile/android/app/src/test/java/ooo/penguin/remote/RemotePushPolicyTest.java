package ooo.penguin.remote;

/** JVM tests for the exact policy used by both native notification paths. */
public final class RemotePushPolicyTest {
    private static final long NOW = 1000;
    private static final long LEASE = 7000;
    private static int assertions;

    private static void expect(boolean condition, String description) {
        assertions++;
        if (!condition) throw new AssertionError(description);
    }

    private static boolean canReceive(boolean signedIn, boolean enabled, boolean bindingAuthorized,
                                      boolean permission, String account, String messageBinding,
                                      String registeredToken, long lease) {
        return RemotePushPolicy.canReceive(signedIn, enabled, bindingAuthorized, permission,
                account, "binding", messageBinding, "token", registeredToken, lease, NOW);
    }

    private static void receiptAuthorization() {
        boolean bound = RemotePushPolicy.confirmedBinding(true, false, LEASE, NOW);
        expect(bound, "confirmed server-enabled binding can receive");
        expect(!RemotePushPolicy.confirmedBinding(false, false, LEASE, NOW), "server disabled binding denied");
        expect(!RemotePushPolicy.confirmedBinding(true, true, LEASE, NOW), "invalid token denied");
        expect(!RemotePushPolicy.confirmedBinding(true, false, NOW, NOW), "lease expiry denied");
        expect(!RemotePushPolicy.confirmedBinding(true, false, 0, NOW), "unknown lease denied");
        // Network/worker availability is intentionally not an input to FCM receipt.
        for (int temporaryStatus : new int[] {0, 403, 429, 503}) {
            expect(RemotePushPolicy.bindingStatus(temporaryStatus, "binding", null)
                    == RemotePushPolicy.BindingStatus.UNAVAILABLE, "temporary status " + temporaryStatus);
            expect(canReceive(true, true, bound, true, "account", "binding", "token", LEASE),
                    "temporary failure keeps prior valid binding, including when no Activity exists");
        }
        expect(RemotePushPolicy.bindingStatus(401, "binding", null)
                == RemotePushPolicy.BindingStatus.ACCOUNT_LOST, "explicit account rejection");
        expect(RemotePushPolicy.bindingStatus(404, "binding", null)
                == RemotePushPolicy.BindingStatus.BINDING_LOST, "explicit absent binding");
        expect(RemotePushPolicy.bindingStatus(200, "binding", "new")
                == RemotePushPolicy.BindingStatus.BINDING_LOST, "replaced binding");
        expect(RemotePushPolicy.bindingStatus(200, "binding", "binding")
                == RemotePushPolicy.BindingStatus.CURRENT, "valid status");
        expect(RemotePushPolicy.bindingStatus(200, "binding", "")
                == RemotePushPolicy.BindingStatus.UNAVAILABLE, "malformed status is not conclusive account loss");
        expect(!canReceive(false, true, bound, true, "account", "binding", "token", LEASE), "logout denied");
        expect(!canReceive(true, false, bound, true, "account", "binding", "token", LEASE), "local preference disabled");
        expect(!canReceive(true, true, false, true, "account", "binding", "token", LEASE), "explicit server rejection denied");
        expect(!canReceive(true, true, bound, false, "account", "binding", "token", LEASE), "OS permission disabled");
        expect(!canReceive(true, true, bound, true, null, "binding", "token", LEASE), "unknown account denied");
        expect(!canReceive(true, true, bound, true, "account", "old-binding", "token", LEASE), "old binding denied");
        expect(!canReceive(true, true, bound, true, "account", "binding", "old-token", LEASE), "rotated token denied");
        expect(!canReceive(true, true, bound, true, "account", "binding", "token", NOW), "expired lease denied");
    }

    private static void sessionIdentity() {
        String old = RemotePushPolicy.sessionFingerprint("relay_session=old-token; locale=zh");
        expect(old != null && old.length() == 64 && !old.contains("old-token"), "session identity is a hash");
        expect(old.equals(RemotePushPolicy.sessionFingerprint("locale=en; relay_session=old-token; csrf=other")),
                "unrelated cookies may change without invalidating receipt");
        expect(!old.equals(RemotePushPolicy.sessionFingerprint("relay_session=new-token")), "session cookie rotation");
        expect(RemotePushPolicy.sessionFingerprint("locale=zh") == null, "missing session cookie");
        expect(RemotePushPolicy.sessionFingerprint("relay_session=") == null, "cleared session cookie");
        expect(RemotePushPolicy.sessionFingerprint(null) == null, "no cookie header");
    }

    private static void foregroundCombinations() {
        for (boolean resumed : new boolean[] {false, true}) {
            for (boolean focused : new boolean[] {false, true}) {
                boolean background = !(resumed && focused);
                expect(RemotePushPolicy.shouldDisplaySystemNotification(resumed, focused) == background,
                        "FCM resumed=" + resumed + " focused=" + focused);
                expect(RemotePushPolicy.shouldDisplayLocalNotification(resumed, focused, false) == background,
                        "fallback resumed=" + resumed + " focused=" + focused);
                expect(!RemotePushPolicy.shouldDisplayLocalNotification(resumed, focused, true),
                        "ready provider suppresses only local fallback");
            }
        }
    }

    public static void main(String[] args) {
        receiptAuthorization();
        sessionIdentity();
        foregroundCombinations();
        System.out.println("RemotePushPolicy: " + assertions + " assertions passed");
    }
}
