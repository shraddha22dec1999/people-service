package com.mishcon.portal.people;

import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Keeps OPA's copy of the register (data.people) in step with the database. OPA decides with
 * it: who is joining, who has left, and, through each person's teams, who their L1 and L2 are.
 *
 * <p>OPA holds pushed data in memory only, so the whole register is published again on a timer
 * as well as after every change. Publishing is idempotent.
 *
 * <p>On an empty database the register OPA was started with (data.json) is copied in first, with
 * each person's teams taken from the teams' member lists. Nothing is published while the
 * database is empty, so OPA's register is never wiped.
 */
@Component
public class OpaRegister {
    private static final Logger log = LoggerFactory.getLogger(OpaRegister.class);
    static final String SYSTEM = "people-service";

    private final PersonRepository people;
    private final OpaClient opa;
    private final EventPublisher events;
    private final Clock clock;
    private final boolean importFromOpa;

    public OpaRegister(PersonRepository people, OpaClient opa, EventPublisher events, Clock clock,
                       @Value("${portal.people.import-from-opa:true}") boolean importFromOpa) {
        this.people = people;
        this.opa = opa;
        this.events = events;
        this.clock = clock;
        this.importFromOpa = importFromOpa;
    }

    /** What OPA sees for each person. No email or HR number: policy does not need them. */
    static Map<String, Object> document(List<Person> all) {
        Map<String, Object> doc = new LinkedHashMap<>();
        for (Person p : all) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", p.name);
            entry.put("title", p.title);
            entry.put("status", p.status.name().toLowerCase());
            entry.put("teams", p.inTeams() ? List.copyOf(p.teams) : List.of());
            if (p.startDate != null) {
                entry.put("startDate", p.startDate.toString());
            }
            if (p.leaveDate != null) {
                entry.put("leaveDate", p.leaveDate.toString());
            }
            doc.put(p.id, entry);
        }
        return doc;
    }

    /**
     * Publish every record OPA does not already hold. Written person by person, because approved
     * joiner requests add people to OPA who are not in this register; replacing the whole document
     * would remove them. Returns false if OPA could not be reached.
     */
    public boolean publish() {
        List<Person> all = people.findAllByOrderByNameAsc();
        if (all.isEmpty()) {
            return false;
        }
        try {
            Map<?, ?> current = opa.getData("people") instanceof Map<?, ?> m ? m : Map.of();
            document(all).forEach((id, entry) -> {
                if (!entry.equals(current.get(id))) {
                    opa.putData("people/" + id, entry);
                }
            });
            return true;
        } catch (ApiException e) {
            log.warn("Could not publish the people register to OPA: {}", e.getMessage());
            return false;
        }
    }

    /** Publish once the current transaction commits, or now if there is none. */
    public void publishAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publish();
                }
            });
        } else {
            publish();
        }
    }

    @Scheduled(fixedDelayString = "${portal.people.opa-sync-ms:30000}", initialDelay = 3000)
    public void sync() {
        importIfEmpty();
        publish();
    }

    /** First start: copy OPA's register (from data.json) into the database. */
    @SuppressWarnings("unchecked")
    void importIfEmpty() {
        if (!importFromOpa || people.count() > 0) {
            return;
        }
        Map<String, Object> register;
        Map<String, Object> teams;
        try {
            register = opa.query("people", Map.of());
            teams = opa.query("teams", Map.of());
        } catch (ApiException e) {
            log.info("OPA not reachable yet, the people register will be imported later: {}", e.getMessage());
            return;
        }
        if (register.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        List<Person> seeded = new ArrayList<>();
        register.forEach((id, value) -> {
            Map<String, Object> p = value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            Person person = new Person();
            person.id = id;
            person.name = String.valueOf(p.getOrDefault("name", id));
            person.title = String.valueOf(p.getOrDefault("title", ""));
            person.status = statusOf(String.valueOf(p.getOrDefault("status", "active")));
            Object start = p.get("startDate");
            person.startDate = start == null ? null : LocalDate.parse(start.toString());
            person.teams = new ArrayList<>(teamsOf(id, teams));
            person.source = Person.Source.SEED;
            person.createdBy = SYSTEM;
            person.createdAt = now;
            seeded.add(person);
        });
        people.saveAll(seeded);
        events.audit(SYSTEM, "PEOPLE_IMPORTED", null,
                "Imported " + seeded.size() + " people from OPA's register into the people register");
        log.info("Imported {} people from OPA's register", seeded.size());
    }

    static Person.Status statusOf(String status) {
        return switch (status.toLowerCase()) {
            case "joining" -> Person.Status.JOINING;
            case "left" -> Person.Status.LEFT;
            case "withdrawn" -> Person.Status.WITHDRAWN;
            default -> Person.Status.ACTIVE;
        };
    }

    @SuppressWarnings("unchecked")
    private static List<String> teamsOf(String id, Map<String, Object> teams) {
        List<String> out = new ArrayList<>();
        teams.forEach((teamId, team) -> {
            Object members = team instanceof Map<?, ?> m ? ((Map<String, Object>) m).get("members") : null;
            if (members instanceof List<?> list && list.contains(id)) {
                out.add(teamId);
            }
        });
        return out;
    }
}
