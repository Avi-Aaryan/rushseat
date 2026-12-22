package dev.rushseat;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class BookingTests {
    static class Adjustable extends Clock {
        final AtomicLong time = new AtomicLong(1_800_000_000_000L);
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return Instant.ofEpochMilli(time.get()); }
    }

    @TestConfiguration
    static class Config {
        @Bean @Primary Adjustable testClock() { return new Adjustable(); }
    }

    @Autowired Adjustable clock;
    @Autowired BookingService service;
    @Autowired BookingApi api;
    @Autowired MockMvc http;
    @Autowired JdbcTemplate sql;

    @Test void oneHundredBuyersOneWinner() throws Exception {
        UUID id = service.create().id();
        var race = api.race(id,"C4",100);
        assertThat(race.attempts()).hasSize(100);
        assertThat(race.winners()).isOne();
        assertThat(race.p95Ms()).isGreaterThanOrEqualTo(race.p50Ms());
        assertThat(service.confirm(id,"C4",race.winningHold().ticket())).isTrue();
        assertThat(service.history(id)).extracting(BookingService.Event::kind).containsExactly("HELD","BOOKED");
        assertThat(api.audit(id).valid()).isTrue();
    }

    @Test void repeatedRequestFromConcurrentClientsIsOneLease() throws Exception {
        var id = service.create().id();
        var key = UUID.randomUUID();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var work = IntStream.range(0,40).mapToObj(i ->
                    pool.submit(() -> service.hold(id,"A1",key))).toList();
            var tickets = new HashSet<UUID>();
            int replays = 0;
            for (var future : work) {
                var result = future.get(10,TimeUnit.SECONDS);
                tickets.add(result.ticket());
                if (result.replay()) replays++;
            }
            assertThat(tickets).hasSize(1).doesNotContainNull();
            assertThat(replays).isEqualTo(39);
        }
        assertThat(service.history(id)).hasSize(1);
    }

    @Test void expiryBoundaryFencesStaleTicket() {
        UUID id = service.create().id();
        var key = UUID.randomUUID();
        var first = service.hold(id,"A1",key);
        clock.time.set(first.expiresMs()-1);
        assertThat(service.hold(id,"A1",UUID.randomUUID()).won()).isFalse();
        clock.time.incrementAndGet();
        assertThat(service.show(id).seats().getFirst().state()).isEqualTo("AVAILABLE");
        var second = service.hold(id,"A1",UUID.randomUUID());
        assertThat(second.ticket()).isNotNull().isNotEqualTo(first.ticket());
        assertThat(service.hold(id,"A1",key).expiresMs()).isEqualTo(first.expiresMs());
        assertThat(service.confirm(id,"A1",first.ticket())).isFalse();
        assertThat(service.confirm(id,"A1",second.ticket())).isTrue();
        assertThat(service.confirm(id,"A1",second.ticket())).isTrue();
        assertThat(api.audit(id)).isEqualTo(new HistoryAudit.Report(true,4,1,List.of()));
    }

    @Test void oldConflictNeverBecomesANewReservation() {
        var id = service.create().id();
        var original = service.hold(id,"A1",UUID.randomUUID());
        var loserKey = UUID.randomUUID();
        assertThat(service.hold(id,"A1",loserKey).won()).isFalse();
        clock.time.set(original.expiresMs());
        assertThat(service.hold(id,"A1",loserKey)).isEqualTo(new BookingService.Hold(null,null,true));
        assertThat(service.confirm(id,"A1",original.ticket())).isFalse();
    }

    @Test void seatsAndShowsAreIndependent() {
        UUID a = service.create().id(), b = service.create().id(), key = UUID.randomUUID();
        var hold = service.hold(a,"A1",key);
        assertThat(service.hold(b,"A1",key).won()).isTrue();
        assertThat(service.hold(a,"A2",key).won()).isTrue();
        assertThat(service.confirm(b,"A1",hold.ticket())).isFalse();
        assertThat(service.confirm(a,"A2",hold.ticket())).isFalse();
    }

    @Test void failureDuringAuditWriteRollsBackInventory() {
        UUID id = service.create().id();
        sql.update("INSERT INTO transition(show_id,code,revision,kind,ticket,at_ms) VALUES(?,'B3',1,'BOOKED',?,0)",
                id, UUID.randomUUID());
        assertThatThrownBy(() -> service.hold(id,"B3",UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(service.show(id).seats()).filteredOn(s -> s.code().equals("B3"))
                .containsExactly(new BookingService.Seat("B3","AVAILABLE",null,0));
        assertThat(api.audit(id).valid()).isFalse();
    }

    @Test void replayRejectsCrossTicketAndRepeatedBooking() {
        var ticket = UUID.randomUUID();
        var log = List.of(new BookingService.Event("A1",1,"HELD",ticket,1,100L),
                new BookingService.Event("A1",2,"BOOKED",UUID.randomUUID(),3,null),
                new BookingService.Event("A1",4,"BOOKED",ticket,5,null));
        assertThat(HistoryAudit.replay(log).issues()).hasSize(3);
    }

    @Test void apiExposesNoTicketInPublicSeatMap() throws Exception {
        UUID id = service.create().id();
        String base = "/api/shows/" + id;
        var first = service.hold(id,"A1",UUID.randomUUID());
        http.perform(get(base)).andExpect(status().isOk())
            .andExpect(jsonPath("$.seats.length()").value(48))
            .andExpect(jsonPath("$.seats[0].ticket").doesNotExist());
        http.perform(post(base+"/seats/A1/hold").header("Idempotency-Key",UUID.randomUUID()))
            .andExpect(status().isConflict());
        http.perform(post(base+"/seats/A1/confirm").contentType("application/json")
                .content("{\"ticket\":\"" + first.ticket() + "\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.booked").value(true));
    }

    @Test void malformedAndUnknownRequestsAreRejected() throws Exception {
        String base = "/api/shows/" + service.create().id() + "/seats/";
        http.perform(post(base+"C1/hold")).andExpect(status().isBadRequest());
        http.perform(post(base+"C1/race?buyers=101")).andExpect(status().isBadRequest());
        http.perform(post(base+"C1/confirm").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest());
        http.perform(post(base+"Z0/hold").header("Idempotency-Key",UUID.randomUUID()))
                .andExpect(status().isNotFound());
    }
}
