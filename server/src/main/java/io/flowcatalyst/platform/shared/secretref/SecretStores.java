package io.flowcatalyst.platform.shared.secretref;

/// The AWS secret stores the resolver reads, per region: the seam tests
/// replace with fakes (no test calls AWS). Production is [AwsSecretStores].
///
/// A reader throws what the AWS SDK throws (`AwsServiceException` with an
/// error code, `SdkClientException`, …); the resolver classifies it
/// ([SecretReferences#classify]). Getting a reader may throw too (a client
/// that cannot be built: no region in the default chain), which the resolver
/// answers `SECRET_REFERENCE_UNAVAILABLE`.
public interface SecretStores {

    /// The Secrets Manager reader for `region`; `null` is the default chain's region.
    SecretsManagerReader secretsManager(String region);

    /// The Parameter Store reader for `region`; `null` is the default chain's region.
    ParameterStoreReader parameterStore(String region);

    /// `GetSecretValue` (stage `AWSCURRENT`).
    @FunctionalInterface
    interface SecretsManagerReader {
        /// The secret's `SecretString`; `null` when it has none (a binary secret).
        String secretString(String nameOrArn);
    }

    /// `GetParameter` with `WithDecryption: true` (String and SecureString).
    @FunctionalInterface
    interface ParameterStoreReader {
        /// The parameter's value, decrypted; `null` when it has none.
        String decryptedValue(String name);
    }

    /// Stores that are never asked: a resolver whose allow-list is empty
    /// refuses every reference before it reaches a store.
    static SecretStores none() {
        return new SecretStores() {
            @Override
            public SecretsManagerReader secretsManager(String region) {
                throw new IllegalStateException("no secret stores are configured");
            }

            @Override
            public ParameterStoreReader parameterStore(String region) {
                throw new IllegalStateException("no secret stores are configured");
            }
        };
    }
}
