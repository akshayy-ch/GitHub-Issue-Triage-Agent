package com.akshay.triageagent.config;

import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.util.StringUtils;

public final class DatabaseConfiguration {

    private DatabaseConfiguration() {
    }

    public static void requireExplicitConnection(DataSourceProperties properties) {
        requireValue(properties.getUrl(), "spring.datasource.url");
        requireValue(properties.getUsername(), "spring.datasource.username");
        requireValue(properties.getPassword(), "spring.datasource.password");
    }

    private static void requireValue(String value, String property) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException(property + " must be explicitly supplied");
        }
    }
}
