package com.akshay.triageagent.config;

import java.sql.Connection;
import java.sql.SQLException;

@FunctionalInterface
interface SchemaRequirement {
    // M0 has no application migrations. M1 supplies a read-only version and migration-success check.
    SchemaRequirement NONE = connection -> State.READY;

    State inspect(Connection connection) throws SQLException;

    enum State {
        READY,
        INCOMPLETE,
        FAILED
    }
}
