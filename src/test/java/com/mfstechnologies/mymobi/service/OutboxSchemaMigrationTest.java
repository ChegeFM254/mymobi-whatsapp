package com.mfstechnologies.mymobi.service;

import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboxSchemaMigrationTest {

    @Test
    void dropsTheStaleTypeCheckConstraintAndClosesTheConnection() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);

        new OutboxSchemaMigration(dataSource).migrate();

        verify(statement).execute("ALTER TABLE outbox_entries DROP CONSTRAINT IF EXISTS outbox_entries_type_check");
        verify(statement).close();
        verify(connection).close();
    }

    @Test
    void aDatabaseFailureIsLoggedNotThrownSoStartupContinues() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("database unavailable"));

        assertThatCode(() -> new OutboxSchemaMigration(dataSource).migrate())
                .doesNotThrowAnyException();
    }
}
