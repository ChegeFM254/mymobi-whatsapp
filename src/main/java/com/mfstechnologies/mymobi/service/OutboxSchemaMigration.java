package com.mfstechnologies.mymobi.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Removes the stale CHECK constraint that Hibernate put on the
 * outbox_entries.type column when the table was first created.
 *
 * WHY THIS EXISTS: OutboxEntry.type is an enum stored as text, and
 * Hibernate adds a CHECK constraint listing the enum's values at the
 * moment it CREATES the table. With ddl-auto=update it never changes that
 * constraint afterwards. The table was created when OutboxEntryType only
 * had OTP_SMS, APPROVAL_CODE_SMS and MPESA_STK_PUSH, so every later type
 * (LOAN_APPLICATION_SUBMIT, LOAN_APPROVAL, LOAN_REPAYMENT_RECORD,
 * CUSTOMER_CREATE, CUSTOMER_PIN_RESET) was rejected by the database and
 * the whole business transaction rolled back.
 *
 * Dropping the constraint is safe: the application only ever writes
 * values from the OutboxEntryType enum, and the dispatcher fails loudly on
 * any type it does not know. The statement is idempotent (IF EXISTS), so
 * running it on every start does no harm. A failure is logged and
 * swallowed so it can never stop the application from starting.
 *
 * A proper schema migration tool (for example Flyway) would be the
 * long-term answer; this is the smallest safe fix for now.
 */
@Component
public class OutboxSchemaMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(OutboxSchemaMigration.class);

    static final String DROP_TYPE_CHECK =
            "ALTER TABLE outbox_entries DROP CONSTRAINT IF EXISTS outbox_entries_type_check";

    private final DataSource dataSource;

    public OutboxSchemaMigration(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void run(ApplicationArguments args) {
        migrate();
    }

    void migrate() {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(DROP_TYPE_CHECK);
            log.info("outbox_schema_migration_done");
        } catch (SQLException | RuntimeException err) {
            log.error("outbox_schema_migration_failed error={}", err.getMessage());
        }
    }
}
