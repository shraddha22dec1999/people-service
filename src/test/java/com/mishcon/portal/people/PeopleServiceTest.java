package com.mishcon.portal.people;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The people register against a real database, with OPA and Kafka played by fakes. */
@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PeopleServiceTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    static final LocalDate TODAY = LocalDate.parse("2026-12-21");
    static final Map<String, Object> TEAMS = Map.of(
            "finance", Map.of("name", "Finance", "l1", List.of("neha"), "l2", List.of("vikram"), "members", List.of("priya")),
            "people", Map.of("name", "People", "l1", List.of("nisha"), "l2", List.of("rajiv"), "members", List.of("kavya")));

    @Autowired PersonRepository people;

    final List<String> audits = new ArrayList<>();
    final List<String> notified = new ArrayList<>();
    final List<Map<String, Object>> published = new ArrayList<>();
    Map<String, Object> opaPeople = Map.of();
    boolean opaDown;
    PeopleService service;
    OpaRegister register;

    @BeforeEach
    void setUp() {
        people.deleteAll();
        Clock clock = Clock.fixed(Instant.parse("2026-12-21T10:00:00Z"), ZoneId.of("Europe/London"));
        EventPublisher events = new EventPublisher(null, new ObjectMapper(), "test", false, null) {
            @Override public void audit(String actor, String action, String requestId, String message) { audits.add(action + " " + message); }
            @Override public void notify(String to, String subject, String body) { notified.add(to + ": " + subject); }
            @Override public void publish(String topic, String key, Object event) {}
        };
        OpaClient opa = new OpaClient("http://unused", "", "") {
            @Override public Decision decide(Map<String, Object> input) {
                boolean hr = List.of("kavya", "super_admin_1").contains(input.get("user"));
                return new Decision(hr, hr ? List.of() : List.of("not allowed"), List.of());
            }
            @Override public Map<String, Object> query(String path, Map<String, Object> input) {
                if (opaDown) {
                    throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "OPA_UNAVAILABLE", "down");
                }
                return switch (path) {
                    case "teams" -> TEAMS;
                    case "people" -> opaPeople;
                    default -> Map.of();
                };
            }
            @Override public Object getData(String path) {
                assertEquals("people", path);
                Map<String, Object> held = new java.util.HashMap<>(opaPeople);
                if (!published.isEmpty()) held.putAll(published.get(published.size() - 1));
                return held;
            }
            @Override public void putData(String path, Object value) {
                assertTrue(path.startsWith("people/"), "must not replace the whole register: " + path);
                Map<String, Object> next = new java.util.HashMap<>(
                        published.isEmpty() ? Map.of() : published.get(published.size() - 1));
                next.put(path.substring("people/".length()), value);
                published.add(next);
            }
        };
        register = new OpaRegister(people, opa, events, clock, true);
        service = new PeopleService(people, opa, register, events, clock, 30);
    }

    PeopleService.JoinerForm zoe(LocalDate start) {
        return new PeopleService.JoinerForm("Zoe", "Zoe Fernandes", "zoe@example.com", "Payroll Analyst",
                List.of("finance"), start);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> lastPublished(String id) {
        return (Map<String, Object>) published.get(published.size() - 1).get(id);
    }

    @Test
    void hrRegistersAJoinerAndOpaHearsAboutIt() {
        PeopleService.PersonView v = service.register(zoe(TODAY.plusDays(14)), "kavya");

        assertEquals("zoe", v.id());
        assertEquals("JOINING", v.status());
        assertEquals("PORTAL", v.source());
        assertEquals(List.of("neha: New joiner: Zoe Fernandes", "zoe: Welcome to the firm"), notified);
        assertTrue(audits.get(0).startsWith("JOINER_REGISTERED Registered joiner Zoe Fernandes (zoe) in Finance"));
        Map<String, Object> opa = lastPublished("zoe");
        assertEquals("joining", opa.get("status"));
        assertEquals(List.of("finance"), opa.get("teams"));
        assertEquals("2027-01-04", opa.get("startDate"));
        assertFalse(opa.containsKey("email"), "OPA gets no email address");
    }

    @Test
    void onlyThePeopleTeamRegisters() {
        ApiException e = assertThrows(ApiException.class, () -> service.register(zoe(TODAY.plusDays(14)), "aman"));
        assertEquals(HttpStatus.FORBIDDEN, e.status());
        assertEquals(0, people.count());
    }

    @Test
    void registrationIsChecked() {
        service.register(zoe(TODAY.plusDays(14)), "kavya");
        assertEquals("PERSON_EXISTS", code(() -> service.register(zoe(TODAY.plusDays(14)), "kavya")));
        assertEquals("BAD_START_DATE", code(() -> service.register(form("yan", TODAY.plusDays(181), "finance"), "kavya")));
        assertEquals("BAD_START_DATE", code(() -> service.register(form("yan", TODAY.minusDays(31), "finance"), "kavya")));
        assertEquals("UNKNOWN_TEAM", code(() -> service.register(form("yan", TODAY, "marketing"), "kavya")));
        assertEquals("TEAM_REQUIRED", code(() -> service.register(form("yan", TODAY, " "), "kavya")));
        assertEquals("BAD_USERNAME", code(() -> service.register(form("Yan Li", TODAY, "finance"), "kavya")));
        assertEquals(1, people.count());
    }

    @Test
    void aNewStartDateIsSavedAndTheManagerTold() {
        service.register(zoe(TODAY.plusDays(14)), "kavya");
        notified.clear();

        PeopleService.PersonView v = service.update("zoe", zoe(TODAY.plusDays(28)), "kavya");

        assertEquals(TODAY.plusDays(28), v.startDate());
        assertEquals("kavya", v.updatedBy());
        assertEquals(List.of("neha: Joiner changed: Zoe Fernandes", "zoe: Your joining details changed"), notified);
        assertEquals("2027-01-18", lastPublished("zoe").get("startDate"));
    }

    @Test
    void aWithdrawnJoinerLeavesEveryTeam() {
        service.register(zoe(TODAY.plusDays(14)), "kavya");
        assertEquals("REASON_REQUIRED", code(() -> service.withdraw("zoe", " ", "kavya")));

        PeopleService.PersonView v = service.withdraw("zoe", "Offer declined", "kavya");

        assertEquals("WITHDRAWN", v.status());
        assertEquals("Offer declined", v.note());
        assertEquals("withdrawn", lastPublished("zoe").get("status"));
        assertEquals(List.of(), lastPublished("zoe").get("teams"));
        assertEquals("NOT_A_JOINER", code(() -> service.update("zoe", zoe(TODAY), "kavya")));
    }

    @Test
    void theHrFeedCreatesUpdatesAndRejectsRecords() {
        service.register(zoe(TODAY.plusDays(14)), "kavya");

        PeopleService.ImportResult first = service.importRecords(List.of(
                new PeopleService.HrRecord("E100", "zoe", "Zoe Fernandes", "zoe@example.com", "Senior Payroll Analyst",
                        List.of("finance"), "joining", TODAY.plusDays(14), null),
                new PeopleService.HrRecord("E101", "omar", "Omar Khan", null, "Analyst", List.of("finance"), "active", null, null),
                new PeopleService.HrRecord("E102", "lee", "Lee Chen", null, "Analyst", List.of("marketing"), "active", null, null),
                new PeopleService.HrRecord("E103", "ana", "Ana Silva", null, "Analyst", List.of("finance"), "joining", null, null)));

        assertEquals(1, first.created());
        assertEquals(1, first.updated());
        assertEquals(2, first.errors().size(), first.errors().toString());
        Person z = people.findById("zoe").orElseThrow();
        assertEquals("Senior Payroll Analyst", z.title);
        assertEquals(Person.Source.PEOPLEHUB, z.source);
        assertEquals("E100", z.externalId);
        assertFalse(people.existsById("lee"), "a rejected record is not saved");

        // The HR system owns the record now: the portal cannot change it.
        assertEquals("HR_OWNED", code(() -> service.update("zoe", zoe(TODAY.plusDays(20)), "kavya")));

        PeopleService.ImportResult second = service.importRecords(List.of(
                new PeopleService.HrRecord("E101", "omar", "Omar Khan", null, "Analyst", List.of("finance"), "left", null, TODAY)));
        assertEquals(1, second.updated());
        assertEquals("left", lastPublished("omar").get("status"));
        assertEquals(List.of(), lastPublished("omar").get("teams"));

        PeopleService.ImportResult third = service.importRecords(List.of(
                new PeopleService.HrRecord("E101", "omar", "Omar Khan", null, "Analyst", List.of("finance"), "left", null, TODAY)));
        assertEquals(1, third.unchanged());
    }

    @Test
    void aBadHrRecordLeavesTheStoredOneAlone() {
        service.importRecords(List.of(new PeopleService.HrRecord("E101", "omar", "Omar Khan", null, "Analyst",
                List.of("finance"), "active", null, null)));
        PeopleService.ImportResult r = service.importRecords(List.of(new PeopleService.HrRecord("E101", "omar",
                "Omar K", null, "Lead", List.of("marketing"), "active", null, null)));
        assertEquals(1, r.errors().size());
        Person omar = people.findById("omar").orElseThrow();
        assertEquals("Omar Khan", omar.name);
        assertEquals(List.of("finance"), omar.teams);
    }

    @Test
    void joinersWellPastTheirStartDateBecomeActive() {
        service.register(zoe(TODAY.minusDays(30)), "kavya");
        service.register(form("yan", TODAY.minusDays(5), "finance"), "kavya");
        Person zoe = people.findById("zoe").orElseThrow();
        zoe.startDate = TODAY.minusDays(31);
        people.save(zoe);

        assertEquals(1, service.activateStartedJoiners());
        assertEquals(Person.Status.ACTIVE, people.findById("zoe").orElseThrow().status);
        assertEquals(Person.Status.JOINING, people.findById("yan").orElseThrow().status);
    }

    @Test
    void theFirstStartCopiesOpasRegisterAndNeverPublishesAnEmptyOne() {
        opaDown = true;
        register.sync();
        assertEquals(0, people.count());
        assertTrue(published.isEmpty(), "an empty database must not wipe OPA's register");

        opaDown = false;
        opaPeople = Map.of(
                "priya", Map.of("name", "Priya Nair", "title", "Financial Analyst", "status", "active"),
                "tara", Map.of("name", "Tara Singh", "title", "Management Accountant", "status", "joining", "startDate", "2027-01-04"));
        register.sync();

        assertEquals(2, people.count());
        Person priya = people.findById("priya").orElseThrow();
        assertEquals(List.of("finance"), priya.teams);
        assertEquals(Person.Source.SEED, priya.source);
        Person tara = people.findById("tara").orElseThrow();
        assertEquals(Person.Status.JOINING, tara.status);
        assertEquals(LocalDate.parse("2027-01-04"), tara.startDate);
        assertEquals(2, published.size(), "one write per person");
        register.sync();
        assertEquals(2, published.size(), "nothing is written when OPA is already up to date");

        opaPeople = Map.of("someone", Map.of("name", "Someone"));
        register.sync();
        assertEquals(2, people.count(), "the import runs only on an empty database");
    }

    @Test
    void recordsAreForThePeopleTeam() {
        service.register(zoe(TODAY.plusDays(14)), "kavya");
        assertEquals(1, service.records("super_admin_1", "joining").size());
        assertEquals(0, service.records("kavya", "active").size());
        assertEquals("BAD_STATUS", code(() -> service.records("kavya", "gone")));
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ApiException.class, () -> service.records("aman", null)).status());
    }

    static PeopleService.JoinerForm form(String id, LocalDate start, String team) {
        return new PeopleService.JoinerForm(id, "Yan Li", null, "Analyst", List.of(team), start);
    }

    static String code(Runnable r) {
        return assertThrows(ApiException.class, r::run).code();
    }
}
