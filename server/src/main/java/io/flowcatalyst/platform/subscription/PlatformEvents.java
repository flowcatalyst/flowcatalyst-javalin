package io.flowcatalyst.platform.subscription;

import io.flowcatalyst.sdk.usecase.UseCaseException;

import java.util.Set;

/// Which of the platform's own events an application's subscription may bind and
/// receive (Go `internal/platform/platformevents`, Go `docs/client-lifecycle-spec.md`
/// §4.5, decision D9, the owner's ruling of 2026-12-04).
///
/// The platform's events (type code `platform:…`) describe every client and every
/// application. An application's subscription (one with an application code: made
/// by the subscription sync or by a function's wiring) receives one only when it is
/// addressed to that application (`msg_events.audience_application_code`), or when
/// its type is one of the three field revocations, delivered unaddressed. A
/// subscription with no application code (the console's) and one of the platform's
/// own application keep receiving every platform event. The fan-out, the sync and
/// the function wiring all use this class, so they cannot disagree.
public final class PlatformEvents {

    /// The code of the platform's own application; its subscriptions are not confined.
    public static final String PLATFORM_APPLICATION = "platform";

    /// The error code of a refused binding (a 400).
    public static final String NOT_SUBSCRIBABLE = "PLATFORM_EVENT_TYPE_NOT_SUBSCRIBABLE";

    /// The platform event types an application may bind, each by its exact code:
    /// the client lifecycle's announcement (addressed); the three field revocations
    /// the framework's `OnFieldRevocation` uses (unaddressed, see
    /// [#DELIVERED_UNADDRESSED]); the seven mail outcomes the framework's
    /// `OnMailOutcomes` subscribes to (not emitted yet; only ever delivered addressed).
    public static final Set<String> BINDABLE = Set.of(
            "platform:lifecycle:client:changed",
            "platform:iam:field-worker:suspended",
            "platform:iam:field-device:revoked",
            "platform:iam:field-session:revoked",
            "platform:mail:delivery:sent",
            "platform:mail:delivery:delivered",
            "platform:mail:delivery:bounced",
            "platform:mail:delivery:complained",
            "platform:mail:delivery:dropped",
            "platform:mail:type:paused",
            "platform:mail:type:resumed");

    /// The platform event types an application receives without an audience: the
    /// field revocations, written once per worker, device or session. A known gap,
    /// decision D11 (address them to the applications granted).
    public static final Set<String> DELIVERED_UNADDRESSED = Set.of(
            "platform:iam:field-worker:suspended",
            "platform:iam:field-device:revoked",
            "platform:iam:field-session:revoked");

    private PlatformEvents() {
    }

    /// Whether a pattern or a type names the platform's events: its first segment is
    /// `platform`. A pattern whose first segment is `*` is not refused; the fan-out
    /// rule keeps platform events from it.
    public static boolean isPlatformPattern(String pattern) {
        if (pattern == null) return false;
        String trimmed = pattern.strip();
        int colon = trimmed.indexOf(':');
        String first = colon < 0 ? trimmed : trimmed.substring(0, colon);
        return PLATFORM_APPLICATION.equals(first);
    }

    /// Refuses a binding of an application's subscription to a platform event type
    /// that is not [#BINDABLE]: a validation error (400)
    /// `PLATFORM_EVENT_TYPE_NOT_SUBSCRIBABLE`. The platform's own application is not
    /// confined.
    public static void checkBinding(String applicationCode, String subscription, String pattern) {
        if (PLATFORM_APPLICATION.equals(applicationCode) || !isPlatformPattern(pattern)
                || BINDABLE.contains(pattern.strip())) {
            return;
        }
        throw UseCaseException.validation(NOT_SUBSCRIBABLE,
                "Subscription '" + subscription + "': the platform's event type '" + pattern
                        + "' cannot be subscribed to by an application (allowed: platform:lifecycle:client:changed, "
                        + "the field revocations and the mail outcomes, each by its exact code)");
    }

    /// The fan-out's rule for a platform event (the audience rule itself is
    /// [Subscription#matchesAudience], applied as well): a subscription with no
    /// application code, or of the platform's own application, receives it; an
    /// application's subscription only when it is addressed to that application or
    /// its type is [#DELIVERED_UNADDRESSED]. Other events are not affected.
    public static boolean applicationMayReceive(String subscriptionApplication, String eventType, String audience) {
        if (subscriptionApplication == null || PLATFORM_APPLICATION.equals(subscriptionApplication)
                || !isPlatformPattern(eventType)) {
            return true;
        }
        if (audience != null) {
            return audience.equals(subscriptionApplication);
        }
        return DELIVERED_UNADDRESSED.contains(eventType);
    }
}
