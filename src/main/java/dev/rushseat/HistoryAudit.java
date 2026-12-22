package dev.rushseat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

/** Replay independent per-seat timelines without trusting the materialized seat states. */
public final class HistoryAudit {
    private HistoryAudit() {}
    public record Report(boolean valid, int transitions, int bookings, List<String> issues) {}
    private record Cursor(int revision, String kind, UUID ticket, Long deadline) {}

    public static Report replay(List<BookingService.Event> events) {
        var issues = new ArrayList<String>();
        var states = new HashMap<String,Cursor>();
        int bookings = 0;
        for (var e : events) {
            Cursor prev = states.getOrDefault(e.code(), new Cursor(0,"EXPIRED",null,null));
            String prefix = e.code() + " #" + e.revision() + " ";
            if (e.revision() != prev.revision() + 1) issues.add(prefix + "missing or repeated revision");
            boolean active = prev.kind().equals("HELD") && e.ticket().equals(prev.ticket()) && prev.deadline() != null;
            boolean ok = switch (e.kind()) {
                case "HELD" -> prev.kind().equals("EXPIRED") && e.expiresMs() != null && e.expiresMs() > e.atMs();
                case "BOOKED" -> active && e.atMs() < prev.deadline() && e.expiresMs() == null;
                case "EXPIRED" -> active && e.atMs() >= prev.deadline() && e.expiresMs() == null;
                default -> false;
            };
            if (!ok) issues.add(prefix + "invalid " + e.kind());
            if (e.kind().equals("BOOKED")) bookings++;
            states.put(e.code(), new Cursor(e.revision(), e.kind(), e.ticket(), e.expiresMs()));
        }
        return new Report(issues.isEmpty(), events.size(), bookings, issues);
    }
}
