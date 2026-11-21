package io.flowcatalyst.platform.platformconfig.operations;

import io.flowcatalyst.platform.platformconfig.ConfigCoordinate;

/// The input DTO for [DeleteProperty] (audit `operation` = `DeletePropertyCommand`;
/// it carries no value, so nothing is masked).
///
/// @param applicationCode the application the setting belongs to
/// @param section         setting group
/// @param property        setting name
/// @param clientId        the canonical client id of a `CLIENT`-scoped value; `null` for `GLOBAL`
/// @param onBehalfOf      who a service account acted for (`X-On-Behalf-Of`); `null` for none
public record DeletePropertyCommand(String applicationCode, String section, String property, String clientId,
                                    String onBehalfOf) {

    /// The coordinate this command addresses (scope derived from `clientId`).
    public ConfigCoordinate coordinate() {
        return ConfigCoordinate.of(applicationCode, section, property, clientId);
    }
}
