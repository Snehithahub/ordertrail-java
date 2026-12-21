package com.ordertrail.config;

import com.ordertrail.sla.SlaRules;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClientBuilder;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;

@Configuration
public class AppConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    SlaRules slaRules(OrderTrailProperties p) {
        return new SlaRules(p.stuckAfterHours(), p.atRiskRatio());
    }

    /**
     * On AWS the instance role supplies credentials (default provider chain). Locally an endpoint override points at
     * DynamoDB Local, which accepts any static credentials. Adaptive retries back off on throttling.
     */
    @Bean(destroyMethod = "close")
    DynamoDbClient dynamoDbClient(OrderTrailProperties p) {
        DynamoDbClientBuilder b = DynamoDbClient.builder()
                .region(Region.of(p.awsRegion()))
                .httpClientBuilder(ApacheHttpClient.builder().maxConnections(64)
                        .connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(10)))
                .overrideConfiguration(c -> c.retryStrategy(
                        AwsRetryStrategy.adaptiveRetryStrategy().toBuilder().maxAttempts(8).build()));
        if (p.ddbEndpoint() != null && !p.ddbEndpoint().isBlank()) {
            b.endpointOverride(URI.create(p.ddbEndpoint()))
                    .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")));
        }
        return b.build();
    }
}
