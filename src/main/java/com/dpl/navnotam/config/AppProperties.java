package com.dpl.navnotam.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

import java.time.Duration;

@ConfigurationProperties(prefix = "app")
public record AppProperties(Mbtiles mbtiles, Geoserver geoserver, Query query, Archive archive, Admin admin, Security security) {

    /**
     * Sign-in rules. allowInsecureHttp permits listening beyond this computer without HTTPS, which sends
     * passwords readable on the network, so it is off unless an operator chooses it.
     */
    public record Security(boolean allowInsecureHttp, Duration sessionTimeout, int maxFailedLogins, Duration lockout,
                           int maxFailedLoginsPerAddress, String initialPasswordFile, String resetAdmin, Duration sessionMaxLifetime) {

        /** However active a session is, after this long the person signs in again. */
        public Duration sessionMaxLifetime() {
            return sessionMaxLifetime == null ? Duration.ofHours(12) : sessionMaxLifetime;
        }
    }

    public record Mbtiles(String path, int poolSize, String mapsDir, DataSize maxUpload) {
    }

    public record Geoserver(boolean enabled, String url, String username, String password, String workspace,
                            String dbHost, int dbPort, String dbName, String dbSchema, String dbUser, String dbPassword) {
    }

    public record Archive(String dir) {
    }

    public record Admin(String username, String password) {
    }

    public record Query(int maxPageSize, int maxMapFeatures, int maxExportFeatures) {
    }
}
