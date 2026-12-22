package dev.rushseat;

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class BookingService {
    static final long HOLD_MS = 90_000;
    private final JdbcTemplate sql;
    private final Clock clock;

    public BookingService(JdbcTemplate sql, Clock clock) {
        this.sql = sql;
        this.clock = clock;
    }

    public record Seat(String code, String state, Long expiresMs, int revision) {}
    public record Show(UUID id, long nowMs, List<Seat> seats) {}
    public record Hold(UUID ticket, Long expiresMs, boolean replay) {
        public boolean won() { return ticket != null; }
    }
    public record Event(String code, int revision, String kind, UUID ticket, long atMs, Long expiresMs) {}
    private record Row(String state, UUID ticket, Long expiresMs, int revision) {
        boolean expired(long now) { return expiresMs != null && now >= expiresMs; }
    }

    @Transactional
    public Show create() {
        UUID id = UUID.randomUUID();
        for (char row = 'A'; row <= 'F'; row++) {
            for (int n = 1; n <= 8; n++) {
                sql.update("INSERT INTO seat(show_id,code,state) VALUES (?,?,'AVAILABLE')", id, "" + row + n);
            }
        }
        return show(id);
    }

    public Show show(UUID id) {
        long now = clock.millis();
        var seats = sql.query("SELECT * FROM seat WHERE show_id=? ORDER BY code", (rs,i) -> {
            Long until = rs.getObject("expires_ms", Long.class);
            boolean stale = until != null && until <= now;
            return new Seat(rs.getString("code"), stale ? "AVAILABLE" : rs.getString("state"),
                    stale ? null : until, rs.getInt("revision"));
        }, id);
        if (seats.isEmpty()) throw missing();
        return new Show(id, now, seats);
    }

    private ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown show or seat");
    }

    private Row lock(UUID show, String code) {
        // Read the clock only AFTER this row lock is granted. A waiter can cross the deadline.
        return sql.query("SELECT * FROM seat WHERE show_id=? AND code=? FOR UPDATE",
                (rs,i) -> new Row(rs.getString("state"), rs.getObject("ticket", UUID.class),
                rs.getObject("expires_ms", Long.class), rs.getInt("revision")), show, code)
                .stream().findFirst().orElseThrow(this::missing);
    }

    private Row change(UUID show, String code, Row previous, String kind, UUID ticket, long at, Long expires) {
        int revision = previous.revision() + 1;
        boolean clear = kind.equals("EXPIRED");
        var next = new Row(clear ? "AVAILABLE" : kind, clear ? null : ticket, expires, revision);
        sql.update("UPDATE seat SET state=?,ticket=?,expires_ms=?,revision=? WHERE show_id=? AND code=?",
                next.state(), next.ticket(), expires, revision, show, code);
        sql.update("INSERT INTO transition(show_id,code,revision,kind,ticket,at_ms,expires_ms) VALUES(?,?,?,?,?,?,?)",
                show, code, revision, kind, ticket, at, expires);
        return next;
    }

    private Row expire(UUID show, String code, Row row, long now) {
        return row.expired(now) ? change(show, code, row, "EXPIRED", row.ticket(), now, null) : row;
    }

    @Transactional
    public Hold hold(UUID show, String code, UUID requestId) {
        Row row = lock(show, code);
        long now = clock.millis();
        var prior = sql.query("SELECT * FROM receipt WHERE show_id=? AND code=? AND request_id=?",
                (rs,i) -> new Hold(rs.getObject("ticket", UUID.class), rs.getObject("expires_ms", Long.class), true),
                show, code, requestId);
        if (!prior.isEmpty()) return prior.getFirst(); // A retry never extends the original deadline.
        row = expire(show, code, row, now);
        UUID ticket = null;
        Long until = null;
        if (row.state().equals("AVAILABLE")) {
            ticket = UUID.randomUUID();
            until = now + HOLD_MS;
            change(show, code, row, "HELD", ticket, now, until);
        }
        sql.update("INSERT INTO receipt(show_id,code,request_id,ticket,expires_ms) VALUES(?,?,?,?,?)",
                show, code, requestId, ticket, until);
        return new Hold(ticket, until, false);
    }

    @Transactional
    public boolean confirm(UUID show, String code, UUID ticket) {
        Row row = lock(show, code);
        long now = clock.millis();
        row = expire(show, code, row, now);
        if (!ticket.equals(row.ticket())) return false;
        if (row.state().equals("HELD")) change(show, code, row, "BOOKED", ticket, now, null);
        return true; // A repeated confirmation of the same ticket is safe.
    }

    public List<Event> history(UUID show) {
        return sql.query("SELECT * FROM transition WHERE show_id=? ORDER BY code,revision",
                (rs,i) -> new Event(rs.getString("code"), rs.getInt("revision"), rs.getString("kind"),
                        rs.getObject("ticket", UUID.class), rs.getLong("at_ms"), rs.getObject("expires_ms", Long.class)), show);
    }
}
