package com.loreatlas.catalog;

import static com.loreatlas.catalog.AccountModels.*;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class BookshelfService {
    static final int CAPACITY = 500;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final CatalogueService catalogue;
    public BookshelfService(JdbcTemplate jdbc, CatalogueService catalogue) {
        this.jdbc = jdbc; this.named = new NamedParameterJdbcTemplate(jdbc); this.catalogue = catalogue;
    }

    public Map<String,Object> list(String accountId) {
        var rows = jdbc.query("SELECT * FROM bookshelf_items WHERE account_id=? ORDER BY updated_at DESC,work_id", this::row, accountId);
        var works = catalogue.byIds(rows.stream().map(Row::workId).toList());
        var items = rows.stream().map(r -> view(r, works.get(r.workId()))).toList();
        return Map.of("items", items, "total", items.size());
    }

    public List<String> readIds(String accountId) {
        return jdbc.queryForList("SELECT work_id FROM bookshelf_items WHERE account_id=? AND status='read' ORDER BY work_id", String.class, accountId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ShelfItem put(String accountId, String workId, ShelfChange change) {
        workId(workId); status(change.status()); expectedVersion(change.expectedVersion(), true);
        long revision = lockAccount(accountId);
        var works = catalogue.byIds(List.of(workId));
        if (!works.containsKey(workId)) throw unknownWork();
        Row current = current(accountId, workId);
        if ((current == null && change.expectedVersion() != 0) || (current != null && current.version() != change.expectedVersion()))
            throw conflict();
        if (current == null && count(accountId) >= CAPACITY) throw capacity();
        long version = nextRevision(accountId, revision);
        OffsetDateTime now = OffsetDateTime.now();
        if (current == null) {
            jdbc.update("INSERT INTO bookshelf_items(account_id,work_id,status,version,added_at,updated_at) VALUES(?,?,?,?,?,?)",
                    accountId, workId, change.status(), version, now, now);
            return new ShelfItem(works.get(workId), change.status(), version, now, now);
        }
        jdbc.update("UPDATE bookshelf_items SET status=?,version=?,updated_at=? WHERE account_id=? AND work_id=?",
                change.status(), version, now, accountId, workId);
        return new ShelfItem(works.get(workId), change.status(), version, current.addedAt(), now);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(String accountId, String workId, Long expectedVersion) {
        workId(workId); expectedVersion(expectedVersion, false);
        long revision = lockAccount(accountId);
        if (jdbc.queryForObject("SELECT COUNT(*) FROM works WHERE id=?", Integer.class, workId) == 0) throw unknownWork();
        Row current = current(accountId, workId);
        if (current == null) return;
        if (current.version() != expectedVersion) throw conflict();
        nextRevision(accountId, revision);
        jdbc.update("DELETE FROM bookshelf_items WHERE account_id=? AND work_id=?", accountId, workId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AccountModels.ImportResult importItems(String accountId, ShelfImport input) {
        if (input.items() == null || input.items().size() > CAPACITY) throw ApiException.invalid("Import at most 500 distinct bookshelf items");
        var incoming = new LinkedHashMap<String,ImportItem>();
        for (ImportItem item : input.items()) {
            if (item == null) throw ApiException.invalid("Bookshelf import item must be an object");
            workId(item.workId()); status(item.status());
            if (incoming.put(item.workId(), item) != null) throw ApiException.invalid("Bookshelf import IDs must be distinct");
        }
        long revision = lockAccount(accountId);
        if (!incoming.isEmpty()) {
            Integer valid = named.queryForObject("SELECT COUNT(*) FROM works WHERE id IN (:ids)", Map.of("ids", incoming.keySet()), Integer.class);
            if (valid == null || valid != incoming.size()) throw unknownWork();
        }
        var existing = new HashSet<>(jdbc.queryForList("SELECT work_id FROM bookshelf_items WHERE account_id=?", String.class, accountId));
        var additions = incoming.values().stream().filter(item -> !existing.contains(item.workId())).toList();
        if (existing.size() + additions.size() > CAPACITY) throw capacity();
        OffsetDateTime now = OffsetDateTime.now();
        for (ImportItem item : additions) {
            revision = nextRevision(accountId, revision);
            jdbc.update("INSERT INTO bookshelf_items(account_id,work_id,status,version,added_at,updated_at) VALUES(?,?,?,?,?,?)",
                    accountId, item.workId(), item.status(), revision, now, now);
        }
        return new AccountModels.ImportResult(additions.size(), incoming.size() - additions.size(), existing.size() + additions.size());
    }

    private long lockAccount(String accountId) {
        var rows = jdbc.queryForList("SELECT shelf_revision FROM accounts WHERE id=? FOR UPDATE", Long.class, accountId);
        if (rows.isEmpty()) throw new ApiException(401, "AUTH_REQUIRED", "Sign in to use your account bookshelf");
        return rows.getFirst();
    }
    // Account-wide monotonic revisions prevent delete/recreate from reusing an old item's version (ABA).
    private long nextRevision(String accountId, long current) {
        if (current >= 9_007_199_254_740_990L) throw new ApiException(409, "VERSION_EXHAUSTED", "Bookshelf version limit reached");
        long next = current + 1;
        jdbc.update("UPDATE accounts SET shelf_revision=? WHERE id=?", next, accountId);
        return next;
    }
    private int count(String accountId) { return Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM bookshelf_items WHERE account_id=?", Integer.class, accountId)); }
    private Row current(String accountId, String workId) {
        var rows = jdbc.query("SELECT * FROM bookshelf_items WHERE account_id=? AND work_id=?", this::row, accountId, workId);
        return rows.isEmpty() ? null : rows.getFirst();
    }
    private Row row(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Row(rs.getString("work_id"), rs.getString("status"), rs.getLong("version"),
                rs.getObject("added_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class));
    }
    private ShelfItem view(Row row, Map<String,Object> work) { return new ShelfItem(work, row.status(), row.version(), row.addedAt(), row.updatedAt()); }
    static void workId(String value) { if (value == null || !value.matches("[a-z0-9][a-z0-9-]{0,119}")) throw ApiException.invalid("Invalid work ID"); }
    private static void status(String value) { if (value == null || !Set.of("want", "reading", "read").contains(value)) throw ApiException.invalid("Unknown bookshelf status"); }
    private static void expectedVersion(Long value, boolean allowZero) {
        if (value == null || value < (allowZero ? 0 : 1) || value > 9_007_199_254_740_991L) throw ApiException.invalid("Invalid expectedVersion");
    }
    private static ApiException conflict() { return new ApiException(409, "VERSION_CONFLICT", "Bookshelf changed; refresh before retrying"); }
    private static ApiException capacity() { return new ApiException(422, "SHELF_CAPACITY_EXCEEDED", "Bookshelf supports at most 500 items"); }
    private static ApiException unknownWork() { return new ApiException(404, "WORK_NOT_FOUND", "Work not found"); }
    private record Row(String workId, String status, long version, OffsetDateTime addedAt, OffsetDateTime updatedAt) {}
}
