package com.example.hetzneriprenewal;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("renewal")
public record RenewalProperties(
        Duration checkInterval,
        Duration alertThreshold,
        Duration outageThreshold,
        int probePort,
        Duration probeTimeout,
        Duration shutdownTimeout,
        String blockedIpsFile,
        Duration blockedIpRetention,
        int maxIpAttempts,
        int spareCount,
        Duration spareRetryInterval,
        Duration spareExhaustedRetryInterval,
        String ipJournalFile,
        Duration newIpTimeout,
        int newIpRetries
) {

}
