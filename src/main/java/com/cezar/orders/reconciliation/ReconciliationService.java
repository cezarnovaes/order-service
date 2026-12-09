package com.cezar.orders.reconciliation;

import com.cezar.orders.shared.DomainException;
import com.cezar.orders.shared.Hashing;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Compares what we recorded with what the gateway says it settled. The file is loaded into a table and the
 * database compares both sides in one statement, instead of one lookup per line.
 */
@Service
class ReconciliationService {


    enum Kind {
        /** The gateway settled a charge we never heard of: a webhook was lost. */
        MISSING_PAYMENT,
        /** We recorded a charge the gateway did not settle. */
        MISSING_IN_SETTLEMENT,
        AMOUNT_MISMATCH,
        /** Settled, but we could not apply it to an order: the customer must be refunded. */
        REFUND_DUE,
        /** The same charge in the files of two different periods: we were paid twice, or will be asked for it back. */
        SETTLED_TWICE
    }

    record Discrepancy(long id, String gatewayReference, UUID orderId, Kind kind, BigDecimal recordedAmount, BigDecimal settledAmount) {
    }

    record Run(long id, Instant from, Instant to, int lines, int discrepancyCount, List<Discrepancy> discrepancies) {
    }

    private final JdbcClient jdbc;
    private final JdbcTemplate batch;

    ReconciliationService(JdbcClient jdbc, JdbcTemplate batch) {
        this.jdbc = jdbc;
        this.batch = batch;
    }

    @Transactional
    Run reconcile(Instant from, Instant to, byte[] content) {
        List<SettlementFile.Line> lines = SettlementFile.parse(content);
        String checksum = Hashing.sha256(content);
        Optional<Long> created = jdbc.sql("""
                        insert into settlement_runs (checksum, period_from, period_to, line_count)
                        values (:checksum, :from, :to, :count)
                        on conflict do nothing returning id""")
                .param("checksum", checksum)
                .param("from", Timestamp.from(from))
                .param("to", Timestamp.from(to))
                .param("count", lines.size())
                .query(Long.class)
                .optional();

        // Sending the same file again does not load it twice, but does compare again: a late webhook may
        // have fixed something since.
        long runId = created.orElseGet(() -> lockExistingRun(checksum, from, to));
        if (created.isPresent()) {
            load(runId, lines);
        } else {
            jdbc.sql("delete from settlement_discrepancies where run_id = :run").param("run", runId).update();
        }
        compare(runId);
        return get(runId, 0);
    }

    @Transactional(readOnly = true)
    Run get(long runId, long after) {
        record Header(Instant from, Instant to, int lines) {
        }
        Header header = jdbc.sql("select period_from, period_to, line_count from settlement_runs where id = :id")
                .param("id", runId)
                .query((rs, n) -> new Header(rs.getTimestamp(1).toInstant(), rs.getTimestamp(2).toInstant(), rs.getInt(3)))
                .optional()
                .orElseThrow(() -> DomainException.notFound("Reconciliation"));
        int count = jdbc.sql("select count(*) from settlement_discrepancies where run_id = :id")
                .param("id", runId)
                .query(Integer.class)
                .single();
        List<Discrepancy> found = jdbc.sql("""
                        select id, gateway_reference, order_id, kind, recorded_amount, settled_amount
                        from settlement_discrepancies where run_id = :id and id > :after order by id limit 500""")
                .param("id", runId)
                .param("after", after)
                .query((rs, n) -> new Discrepancy(rs.getLong(1), rs.getString(2), rs.getObject(3, UUID.class),
                        Kind.valueOf(rs.getString(4)), rs.getBigDecimal(5), rs.getBigDecimal(6)))
                .list();
        return new Run(runId, header.from(), header.to(), header.lines(), count, found);
    }

    /** Locked, so two uploads of one file cannot rebuild its discrepancies at the same time. */
    private long lockExistingRun(String checksum, Instant from, Instant to) {
        return jdbc.sql("""
                        select id from settlement_runs
                        where checksum = :checksum and period_from = :from and period_to = :to for update""")
                .param("checksum", checksum)
                .param("from", Timestamp.from(from))
                .param("to", Timestamp.from(to))
                .query(Long.class)
                .single();
    }

    private void load(long runId, List<SettlementFile.Line> lines) {
        batch.batchUpdate("insert into settlement_lines (run_id, gateway_reference, amount) values (?, ?, ?)",
                lines.stream().map(line -> new Object[]{runId, line.gatewayReference(), line.amount()}).toList());
    }

    /**
     * Midnight is the trap: a charge made at 23:59 is often settled in the next day's file. So a line is looked up
     * among all our payments, whatever their date, and a payment is missing only if no other day's file has it either. Files for overlapping
     * periods are versions of each other (a corrected file), and do not count.
     */
    private void compare(long runId) {
        jdbc.sql("""
                        insert into settlement_discrepancies
                            (run_id, gateway_reference, order_id, kind, recorded_amount, settled_amount)
                        select s.run_id, s.gateway_reference, p.order_id, kind, p.amount, s.amount
                        from settlement_lines s
                        join settlement_runs r on r.id = s.run_id
                        left join payments p on p.gateway_reference = s.gateway_reference
                        cross join lateral (select case
                            when p.id is null then 'MISSING_PAYMENT'
                            when exists (select 1 from settlement_lines other join settlement_runs o on o.id = other.run_id
                                         where other.gateway_reference = s.gateway_reference
                                           and (o.period_to <= r.period_from or o.period_from >= r.period_to))
                                then 'SETTLED_TWICE'
                            when p.status = 'REVIEW' and p.resolved_at is null then 'REFUND_DUE'
                            when p.amount <> s.amount then 'AMOUNT_MISMATCH'
                        end as kind) problem
                        where s.run_id = :run and kind is not null
                        union all
                        select r.id, p.gateway_reference, p.order_id, 'MISSING_IN_SETTLEMENT', p.amount, null
                        from settlement_runs r
                        join payments p on p.occurred_at >= r.period_from and p.occurred_at < r.period_to
                        where r.id = :run
                          and not exists (select 1 from settlement_lines s join settlement_runs o on o.id = s.run_id
                                          where s.gateway_reference = p.gateway_reference
                                            and (o.id = r.id or o.period_to <= r.period_from or o.period_from >= r.period_to))""")
                .param("run", runId)
                .update();
    }
}
