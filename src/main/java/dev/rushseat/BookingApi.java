package dev.rushseat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/shows")
public class BookingApi {
    private final BookingService service;
    private final Semaphore demoSlots = new Semaphore(2);

    public BookingApi(BookingService service) { this.service = service; }
    public record Confirmation(UUID ticket) {}
    public record Booking(boolean booked) {}
    public record Result(int buyer, boolean won, double durationMs) {}
    public record Race(List<Result> attempts, int winners, double p50Ms, double p95Ms, BookingService.Hold winningHold) {}
    private record Attempt(Result result, BookingService.Hold hold) {}

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public BookingService.Show create() { return service.create(); }

    @GetMapping("/{id}")
    public BookingService.Show get(@PathVariable UUID id) { return service.show(id); }

    @GetMapping("/{id}/audit")
    public HistoryAudit.Report audit(@PathVariable UUID id) {
        service.show(id);
        return HistoryAudit.replay(service.history(id));
    }

    @PostMapping("/{id}/seats/{code}/hold")
    public ResponseEntity<BookingService.Hold> hold(@PathVariable UUID id, @PathVariable String code,
            @RequestHeader("Idempotency-Key") UUID requestId) {
        var result = service.hold(id, code, requestId);
        return ResponseEntity.status(result.won() ? HttpStatus.OK : HttpStatus.CONFLICT).body(result);
    }

    @PostMapping("/{id}/seats/{code}/confirm")
    public ResponseEntity<Booking> confirm(@PathVariable UUID id, @PathVariable String code,
            @RequestBody Confirmation body) {
        if (body.ticket() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        boolean booked = service.confirm(id, code, body.ticket());
        return ResponseEntity.status(booked ? HttpStatus.OK : HttpStatus.CONFLICT).body(new Booking(booked));
    }

    @PostMapping("/{id}/seats/{code}/race")
    public Race race(@PathVariable UUID id, @PathVariable String code, @RequestParam int buyers)
            throws InterruptedException, ExecutionException {
        if (buyers < 2 || buyers > 100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if (service.show(id).seats().stream().noneMatch(s -> s.code().equals(code)))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (!demoSlots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        // Every contender calls the transactional service independently. Never hold a DB connection at the gate.
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CountDownLatch(1);
            var futures = new ArrayList<Future<Attempt>>();
            for (int n = 1; n <= buyers; n++) {
                int buyer = n;
                futures.add(pool.submit(() -> {
                    UUID key = UUID.randomUUID();
                    gate.await();
                    long start = System.nanoTime();
                    var hold = service.hold(id, code, key);
                    double ms = (System.nanoTime() - start) / 1_000_000.0;
                    return new Attempt(new Result(buyer, hold.won(), ms), hold);
                }));
            }
            gate.countDown();
            var attempts = new ArrayList<Result>();
            BookingService.Hold winner = null;
            int wins = 0;
            for (var f : futures) {
                var a = f.get();
                attempts.add(a.result());
                if (a.hold().won()) { winner = a.hold(); wins++; }
            }
            var times = attempts.stream().mapToDouble(Result::durationMs).sorted().toArray();
            return new Race(attempts, wins, percentile(times, .50), percentile(times, .95), winner);
        } finally {
            demoSlots.release();
        }
    }

    private static double percentile(double[] sorted, double q) {
        return sorted[(int) Math.ceil(q * sorted.length) - 1];
    }
}
