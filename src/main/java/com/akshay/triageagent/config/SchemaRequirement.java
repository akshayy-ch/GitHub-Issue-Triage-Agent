package com.akshay.triageagent.config;

import java.sql.Connection;
import java.sql.SQLException;

@FunctionalInterface
interface SchemaRequirement {
    // API must reach context refresh to run Flyway on an empty database.
    SchemaRequirement NONE = connection -> State.READY;

    State inspect(Connection connection) throws SQLException;

    enum State {
        READY,
        INCOMPLETE,
        FAILED
    }
}
