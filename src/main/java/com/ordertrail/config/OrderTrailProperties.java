package com.ordertrail.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Settings under {@code ordertrail.*}; environment variables are mapped in application.yml. */
@Validated
@ConfigurationProperties("ordertrail")
public record OrderTrailProperties(
        @NotBlank String awsRegion,
        @NotBlank String ddbTable,
        String ddbEndpoint,                     // only set for DynamoDB Local
        @Min(1) @Max(64) int ddbParallelism,    // concurrent BatchGet/BatchWrite calls
        @Positive double stuckAfterHours,       // open shipment with no event for this long
        @Positive double atRiskRatio,           // share of promised time used without going out for delivery
        @Min(1) @Max(5000) int scanPageSize,    // orders per PostgreSQL page during a scan
        String reportDir,                       // scan reports (the EBS data volume on AWS)
        Security security,
        Kafka kafka) {

    public record Security(String jwtSecret, String issuerUri, @NotBlank String audience) {
    }

    public record Kafka(boolean enabled, @NotBlank String topic) {
    }
}
