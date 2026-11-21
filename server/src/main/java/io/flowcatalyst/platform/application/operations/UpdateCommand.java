package io.flowcatalyst.platform.application.operations;

/// The input DTO for [UpdateApplication] (audit `operation` = `UpdateCommand`).
/// PATCH semantics: a `null` field is left unchanged (spec §3).
///
/// @param type `APPLICATION` or `INTEGRATION`; `null` leaves the type unchanged (spec §3.1)
public record UpdateCommand(String id, String name, String description, String iconUrl, String website,
                            String logo, String logoMimeType, String defaultBaseUrl, String type) {

    /// Every field but the type.
    public UpdateCommand(String id, String name, String description, String iconUrl, String website,
                         String logo, String logoMimeType, String defaultBaseUrl) {
        this(id, name, description, iconUrl, website, logo, logoMimeType, defaultBaseUrl, null);
    }
}
