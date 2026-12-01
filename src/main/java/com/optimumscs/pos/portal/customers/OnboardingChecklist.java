package com.optimumscs.pos.portal.customers;

import com.optimumscs.pos.tenancy.CustomerStatus;
import com.optimumscs.pos.tenancy.context.CurrentCustomer;
import com.optimumscs.pos.tenancy.context.CustomerContext;
import com.optimumscs.pos.tenancy.routing.AppSchemaVersion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * T3-2: a customer's onboarding checklist for the portal (docs/2026-12-01-customer-management.md), read-only. Two items
 * from the platform database (database ready, schema current); five from the customer's own database, read as COUNTS
 * only, through its pool inside its customer context (ACTIVE customers only): first admin invited, invite accepted, menu
 * items, a till registered, a first sale. No name, email, amount or other customer data leaves the customer's database.
 *
 * <p>The counts are kept for {@link #TTL} per customer (the portal's list asks for every customer), and dropped at once
 * when the portal changes that customer. A count that can't be read (the database unreachable, 3 s) shows as unknown.
 */
@Component
@ConditionalOnProperty(name = "app.portal.enabled", havingValue = "true")
public class OnboardingChecklist {
    public static final Duration TTL = Duration.ofSeconds(60);
    private static final Logger log = LoggerFactory.getLogger(OnboardingChecklist.class);
    private static final String COUNTS = """
            SELECT (SELECT COUNT_BIG(*) FROM [user_invites] WHERE [purpose] = 'FIRST_ADMIN'),
                   (SELECT COUNT_BIG(*) FROM [user_invites] WHERE [purpose] = 'FIRST_ADMIN' AND [used_at] IS NOT NULL),
                   (SELECT COUNT_BIG(*) FROM [meal_catalog] WHERE [active] = 1),
                   (SELECT COUNT_BIG(*) FROM [devices] WHERE [status] = 'ACTIVE'),
                   CAST(CASE WHEN EXISTS (SELECT 1 FROM [orders] WHERE [status] NOT IN ('VOIDED', 'REFUNDED')) THEN 1 ELSE 0 END AS bigint)""";

    /** An item: done or not, and its count where it has one (null: none, or unknown). */
    public record Item(String key, boolean done, Long count) {
    }

    /** countsRead: false when the customer's counts couldn't be read (not ACTIVE, or unreachable). */
    public record Checklist(List<Item> items, int done, int total, boolean countsRead) {
    }

    private record Counts(long invited, long accepted, long menuItems, long tills, long sales, Instant readAt) {
    }

    private final JdbcTemplate customerDatabase;
    private final Clock clock;
    private final ConcurrentHashMap<String, Counts> cache = new ConcurrentHashMap<>();

    public OnboardingChecklist(DataSource dataSource, Clock clock) {
        this.customerDatabase = new JdbcTemplate(dataSource);
        this.customerDatabase.setQueryTimeout(3);
        this.clock = clock;
    }

    /** The checklist of a customer as the platform database has it (status, last migrated version, database registered). */
    public Checklist of(long id, String slug, String status, boolean hasDatabase, String schemaVersion) {
        var databaseReady = hasDatabase && schemaVersion != null;
        var schemaCurrent = schemaVersion != null && schemaVersion.equals(AppSchemaVersion.latest().getVersion());
        var counts = CustomerStatus.ACTIVE.name().equals(status) ? counts(new CurrentCustomer(id, slug)) : null;
        var items = List.of(
                new Item("DATABASE_READY", databaseReady, null),
                new Item("SCHEMA_CURRENT", schemaCurrent, null),
                new Item("FIRST_ADMIN_INVITED", counts != null && counts.invited() > 0, counts == null ? null : counts.invited()),
                new Item("INVITE_ACCEPTED", counts != null && counts.accepted() > 0, counts == null ? null : counts.accepted()),
                new Item("MENU_ITEMS", counts != null && counts.menuItems() > 0, counts == null ? null : counts.menuItems()),
                new Item("TILL_REGISTERED", counts != null && counts.tills() > 0, counts == null ? null : counts.tills()),
                new Item("FIRST_SALE", counts != null && counts.sales() > 0, null));
        return new Checklist(items, (int) items.stream().filter(Item::done).count(), items.size(), counts != null);
    }

    /** Drops the customer's kept counts (the portal changed it). */
    public void forget(long id, String slug) {
        cache.remove(id + ":" + slug);
    }

    private Counts counts(CurrentCustomer customer) {
        var key = customer.id() + ":" + customer.slug();
        var kept = cache.get(key);
        var now = clock.instant();
        if (kept != null && kept.readAt().plus(TTL).isAfter(now)) {
            return kept;
        }
        try {
            var read = CustomerContext.callAs(customer, () -> customerDatabase.queryForObject(COUNTS, (rs, n) ->
                    new Counts(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), now)));
            cache.put(key, read);
            return read;
        } catch (RuntimeException e) {
            log.warn("portal: the onboarding counts of {} couldn't be read ({})", customer.slug(), e.getClass().getSimpleName());
            return null;
        }
    }
}
