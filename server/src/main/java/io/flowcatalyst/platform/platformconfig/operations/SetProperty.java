package io.flowcatalyst.platform.platformconfig.operations;

import io.flowcatalyst.platform.platformconfig.ConfigCoordinate;
import io.flowcatalyst.platform.platformconfig.ConfigValueType;
import io.flowcatalyst.platform.platformconfig.PlatformConfig;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRules;
import io.flowcatalyst.platform.platformconfig.operations.PlatformConfigEvents.PropertySet;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.Plan;

/// Creates or replaces the value at a [ConfigCoordinate] and emits
/// [PropertySet] (`docs/spec/platformconfig.md` §2, §3, §5). The reserved
/// section (ingestion settings) is refused: 400 `CONFIG_SECTION_RESERVED`.
///
/// Its authorize phase is the whole write rule, whoever runs it
/// ([PlatformConfigRules#authorizeSet]): the application confinement, the
/// manage permission (`CONFIG_MANAGE`, or `APP_SVC_CONFIG_MANAGE` for an
/// application-bound service account) and the client confinement. Then a
/// value for an application code that names no application is 404
/// `Application_NOT_FOUND`, a `SECRET`'s value may be neither the mask
/// `***` nor empty, nor an external secret reference the platform does not
/// resolve or does not allow for the row ([#validSecretValue]), and a `SECRET` with no
/// encryption key configured is refused (`ENCRYPTION_NOT_CONFIGURED`),
/// never stored in plaintext.
public final class SetProperty {

    private SetProperty() {
    }

    public static Operation<SetPropertyCommand, PropertySet> of(PlatformConfigRules rules) {
        var configs = rules.configs();
        var references = rules.secretReferences();
        return Operation.<SetPropertyCommand, PropertySet>named("SetProperty")
                .validate(cmd -> {
                    UseCaseException.requireNonBlank(cmd.applicationCode(), "FIELD_REQUIRED", "applicationCode is required");
                    UseCaseException.requireNonBlank(cmd.section(), "FIELD_REQUIRED", "section is required");
                    UseCaseException.requireNonBlank(cmd.property(), "FIELD_REQUIRED", "property is required");
                    PlatformConfigRules.requireWritableSection(cmd.section());
                    if (cmd.value() == null) {
                        throw UseCaseException.validation("FIELD_REQUIRED", "value is required");
                    }
                    // INVALID_VALUE_TYPE before any read (Go's order); a named SECRET's value checked here.
                    if (cmd.valueType() != null && ConfigValueType.parseWire(cmd.valueType()) == ConfigValueType.SECRET) {
                        validSecretValue(cmd.value(), cmd.coordinate(), references);
                    }
                })
                .authorize(cmd -> rules.authorizeSet(Auth.current(), cmd.applicationCode(), cmd.clientId()))
                .execute((cmd, ec) -> {
                    rules.requireApplication(cmd.applicationCode());
                    ConfigCoordinate coordinate = cmd.coordinate();
                    ConfigValueType valueType = cmd.valueType() == null ? null : ConfigValueType.parseWire(cmd.valueType());
                    PlatformConfig c = configs.findByCoordinate(coordinate)
                            .orElseGet(() -> PlatformConfig.create(coordinate, cmd.value()))
                            .set(cmd.value(), valueType, cmd.description());
                    if (c.isSecret()) {
                        // A SECRET kept by leaving valueType out is checked here, where the stored type is known.
                        validSecretValue(cmd.value(), coordinate, references);
                        if (!configs.storesSecrets()) {
                            throw HttpError.badRequest("ENCRYPTION_NOT_CONFIGURED",
                                    "a SECRET value cannot be stored: no encryption key is configured (FLOWCATALYST_APP_KEY)");
                        }
                    }
                    return Plan.save(c, configs, PropertySet.of(ec, c));
                });
    }

    /// The check every `SECRET` value passes before it is written: **the one
    /// place a secret's new value is validated** (`owner` is the row it is
    /// written to). Refuses the mask every read answers (`SECRET_VALUE_MASKED`
    /// — written back, it would replace the secret with `***`) and an empty
    /// value (`SECRET_VALUE_REQUIRED`); then the external-reference check
    /// ([SecretReferences#checkWrite], `docs/spec/secret-references.md` §2):
    /// `gcp-sm://`, `vault://`, `env://` are `SECRET_REFERENCE_UNSUPPORTED`, and
    /// an `aws-sm://` / `aws-ps://` reference the allow-list does not admit for
    /// `owner`'s application and client is `SECRET_REFERENCE_NOT_ALLOWED`. The
    /// secrets an ingestion's config write supplies pass it too
    /// (`SetIngestionConfig`, owner the ingestion's application and client).
    public static void validSecretValue(String value, ConfigCoordinate owner, SecretReferences references) {
        validSecretShape(value);
        references.checkWrite(value, PlatformConfigRules.ownerOf(owner));
    }

    /// The part of [#validSecretValue] that needs no row (Go `ValidSecretShape`):
    /// neither the mask (`SECRET_VALUE_MASKED`) nor empty (`SECRET_VALUE_REQUIRED`).
    /// A caller that does not know the row yet runs it with
    /// [SecretReferences#precheckWrite], and [#validSecretValue] once it does.
    public static void validSecretShape(String value) {
        switch (value.strip()) {
            case PlatformConfig.MASKED_VALUE -> throw UseCaseException.validation("SECRET_VALUE_MASKED",
                    "\"***\" is the mask a read returns for a secret, not its value; send the new secret value, "
                            + "or do not set the property to leave it unchanged");
            case "" -> throw UseCaseException.validation("SECRET_VALUE_REQUIRED", "a secret's value is required");
            default -> {
                // any other value is a secret the caller means to store
            }
        }
    }
}
