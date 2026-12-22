package ch.furchert.homelab.data.webanalytics.ingest;

import ch.furchert.homelab.data.config.WebAnalyticsProperties;
import ch.furchert.homelab.data.support.WebAnalyticsFixtures;
import ch.furchert.homelab.data.webanalytics.ingest.IngestDtos.EdgeDrops;
import ch.furchert.homelab.data.webanalytics.ingest.IngestDtos.IngestRequest;
import ch.furchert.homelab.data.webanalytics.ingest.WebAnalyticsRepository.StoredKey;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@code webanalytics_last_event_timestamp_seconds}: the {@code received_at} of the newest stored event. */
class IngestGaugesTest {

    private static final Instant NOW = Instant.parse("2026-11-08T12:00:00.500Z");
    private static final Instant STORED = NOW.minusSeconds(3600);

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final WebAnalyticsProperties properties = new WebAnalyticsProperties(
            new WebAnalyticsProperties.Api(List.of("furchert-ch"), List.of("furchert-ch")), ZoneId.of("Europe/Zurich"),
            new WebAnalyticsProperties.Coverage(null));
    private final IngestCaps caps = new IngestCaps(clock, properties);
    private final IngestActivity activity = new IngestActivity(caps);
    private final WebAnalyticsRepository repository = mock(WebAnalyticsRepository.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final IngestService service = new IngestService(new EventValidator(), repository,
            new EnquiryDeduplicator(clock), new WebAnalyticsMetrics(registry), clock, properties, activity, caps,
            new Tombstones(clock));

    @BeforeEach
    void setUp() {
        new IngestGauges(registry, caps, activity, mock(JdbcTemplate.class));
        when(repository.analyticsPerHour(any())).thenReturn(Map.of());
        when(repository.existing(anyCollection(), anyCollection())).thenReturn(List.of());
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    @Test
    void isNaNWhileNoEventWasEverStored() {
        seed();

        assertThat(gauge()).isNaN();
    }

    @Test
    void isSeededFromTheDatabase() {
        when(repository.newestReceivedAt()).thenReturn(STORED);

        seed();

        assertThat(gauge()).isEqualTo(seconds(STORED));
    }

    @Test
    void movesWhenAnEventIsStoredAndCommitted() {
        when(repository.newestReceivedAt()).thenReturn(STORED);
        seed();
        when(repository.insertEvents(any(), anyString())).thenReturn(new int[]{1});

        service.ingest(batch(click()), "furchert-ch");
        assertThat(gauge()).isEqualTo(seconds(STORED));
        commit();

        assertThat(gauge()).isEqualTo(seconds(NOW.minusSeconds(60))); // the fixture receivedAt is now-1m
    }

    @Test
    void duplicatesRejectsAndEnquiriesDoNotMoveIt() {
        when(repository.newestReceivedAt()).thenReturn(STORED);
        seed();
        Map<String, Object> stored = click();
        Map<String, Object> lostRace = click();
        when(repository.existing(anyCollection(), anyCollection())).thenReturn(List.of(new StoredKey(
                UUID.fromString((String) stored.get("eventId")), null, null)));
        when(repository.insertEvents(any(), anyString())).thenReturn(new int[]{0});

        IngestOutcome outcome = service.ingest(batch(stored, lostRace,
                WebAnalyticsFixtures.event("click", NOW, Map.of("clickTarget", "bad_id")),
                WebAnalyticsFixtures.event("enquiry", NOW)), "furchert-ch");
        commit();

        assertThat(outcome.duplicates()).isEqualTo(2);
        assertThat(outcome.rejectedTotal()).isEqualTo(1);
        assertThat(outcome.enquiries()).isEqualTo(1);
        assertThat(gauge()).isEqualTo(seconds(STORED));
    }

    private void seed() {
        @SuppressWarnings("unchecked")
        ObjectProvider<TaskScheduler> scheduler = mock(ObjectProvider.class);
        new IngestActivitySeeder(activity, caps, repository, clock, scheduler).seed();
    }

    private double gauge() {
        return registry.get("webanalytics.last.event.timestamp.seconds").gauge().value();
    }

    private static double seconds(Instant instant) {
        return instant.toEpochMilli() / 1000.0;
    }

    private static Map<String, Object> click() {
        return WebAnalyticsFixtures.event("click", NOW);
    }

    @SafeVarargs
    private static IngestRequest batch(Map<String, Object>... events) {
        return new IngestRequest(java.util.Arrays.stream(events).map(WebAnalyticsFixtures::toDto).toList(),
                new EdgeDrops(0, 0, 0, 0, 0, 0, 0, 0, 0));
    }

    private static void commit() {
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
    }
}
