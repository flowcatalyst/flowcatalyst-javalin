package io.flowcatalyst.platform.shared.secretref;

import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClientBuilder;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.SsmClientBuilder;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;
import software.amazon.awssdk.services.ssm.model.GetParameterResponse;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/// The production [SecretStores]: one Secrets Manager and one Parameter Store
/// client per region, each built on first use from the default credential
/// chain (environment, ECS task role, instance profile, …) and the default
/// region chain when the reference names no region. No client exists until a
/// reference is resolved, so a platform with the feature off never builds one.
///
/// Every call is bounded ([#CALL_TIMEOUT], retries included): the resolver
/// shares one fetch among concurrent callers, so no caller's own wait can be
/// the bound.
public final class AwsSecretStores implements SecretStores {

    /// The longest one fetch may take (Go `fetchTimeout`).
    public static final Duration CALL_TIMEOUT = Duration.ofSeconds(30);

    /// The key of the default chain's region in the client maps.
    private static final String DEFAULT_REGION = "";

    // Each map is the clients built so far, one per region; computeIfAbsent builds one at most once.
    private final ConcurrentMap<String, SecretsManagerClient> secretsManager = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, SsmClient> parameterStore = new ConcurrentHashMap<>();

    @Override
    public SecretsManagerReader secretsManager(String region) {
        SecretsManagerClient client = secretsManager.computeIfAbsent(key(region), r -> {
            SecretsManagerClientBuilder b = SecretsManagerClient.builder()
                    .httpClientBuilder(Apache5HttpClient.builder())
                    .overrideConfiguration(bounded());
            if (!r.isEmpty()) b.region(Region.of(r));
            return b.build();
        });
        return id -> client.getSecretValue(GetSecretValueRequest.builder().secretId(id).build()).secretString();
    }

    @Override
    public ParameterStoreReader parameterStore(String region) {
        SsmClient client = parameterStore.computeIfAbsent(key(region), r -> {
            SsmClientBuilder b = SsmClient.builder()
                    .httpClientBuilder(Apache5HttpClient.builder())
                    .overrideConfiguration(bounded());
            if (!r.isEmpty()) b.region(Region.of(r));
            return b.build();
        });
        return name -> {
            GetParameterResponse out = client.getParameter(GetParameterRequest.builder().name(name).withDecryption(true).build());
            return out.parameter() == null ? null : out.parameter().value();
        };
    }

    private static String key(String region) {
        return region == null ? DEFAULT_REGION : region;
    }

    private static ClientOverrideConfiguration bounded() {
        return ClientOverrideConfiguration.builder().apiCallTimeout(CALL_TIMEOUT).build();
    }
}
