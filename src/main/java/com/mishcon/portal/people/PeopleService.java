package com.mishcon.portal.people;

import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.EventPublisher;
import com.mishcon.portal.common.OpaClient;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The people register: who works here, who is about to, and in which teams.
 *
 * <p>The People team (and super admins) register joiners before their first day, change their
 * details and withdraw them if the offer falls through. OPA's "manage_people" rule decides who
 * may. When the HR system feeds the portal, its records are imported here and win over portal
 * edits. Every change is audited and published to OPA.
 */
@Service
public class PeopleService {
    /** The SSO username: lower case, starts with a letter. */
    static final Pattern ID = Pattern.compile("^[a-z][a-z0-9._-]{1,63}$");
    static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    /** Same window as a joiner journey's start date in request-service. */
    static final int START_DAYS_BEFORE = 30;
    static final int START_DAYS_AFTER = 180;

    private final PersonRepository people;
    private final OpaClient opa;
    private final OpaRegister register;
    private final EventPublisher events;
    private final Clock clock;
    private final int joiningGraceDays;

    public PeopleService(PersonRepository people, OpaClient opa, OpaRegister register, EventPublisher events,
                         Clock clock, @Value("${portal.people.joining-grace-days:30}") int joiningGraceDays) {
        this.people = people;
        this.opa = opa;
        this.register = register;
        this.events = events;
        this.clock = clock;
        this.joiningGraceDays = joiningGraceDays;
    }

    public record JoinerForm(String id, String name, String email, String title, List<String> teams,
                             LocalDate startDate) {}

    public record PersonView(String id, String name, String email, String title, List<String> teams,
                             String status, LocalDate startDate, LocalDate leaveDate, String source,
                             String externalId, String note, String createdBy, Instant createdAt,
                             String updatedBy, Instant updatedAt) {
        static PersonView of(Person p) {
            return new PersonView(p.id, p.name, p.email, p.title, List.copyOf(p.teams), p.status.name(),
                    p.startDate, p.leaveDate, p.source.name(), p.externalId, p.note, p.createdBy, p.createdAt,
                    p.updatedBy, p.updatedAt);
        }
    }

    /** One record from the HR system (PeopleHub). status: joining, active or left. */
    public record HrRecord(String employeeId, String username, String name, String email, String title,
                           List<String> teams, String status, LocalDate startDate, LocalDate leaveDate) {}

    public record ImportResult(int created, int updated, int unchanged, List<String> errors) {}

    // ---- Reading ---------------------------------------------------------------------------

    /** Full records, with email and HR details: the People team and super admins only. */
    @Transactional(readOnly = true)
    public List<PersonView> records(String user, String status) {
        requireManage(user);
        List<Person> all = status == null || status.isBlank()
                ? people.findAllByOrderByNameAsc()
                : people.findByStatusOrderByStartDateAscNameAsc(parseStatus(status));
        return all.stream().map(PersonView::of).toList();
    }

    /** Everyone, for service-to-service reads. */
    @Transactional(readOnly = true)
    public List<PersonView> everyone() {
        return people.findAllByOrderByNameAsc().stream().map(PersonView::of).toList();
    }

    // ---- The People team's changes --------------------------------------------------------------

    @Transactional
    public PersonView register(JoinerForm in, String user) {
        requireManage(user);
        String id = in.id() == null ? "" : in.id().trim().toLowerCase();
        if (!ID.matcher(id).matches()) {
            throw ApiException.badRequest("BAD_USERNAME",
                    "Username must be 2-64 characters: lower-case letters, digits, dot, dash or underscore, starting with a letter");
        }
        if (people.existsById(id)) {
            throw ApiException.conflict("PERSON_EXISTS", id + " is already in the people register");
        }
        Map<String, Object> teams = teams();
        Person p = new Person();
        p.id = id;
        apply(p, in, teams);
        p.status = Person.Status.JOINING;
        p.source = Person.Source.PORTAL;
        p.createdBy = user;
        p.createdAt = clock.instant();
        people.save(p);
        events.audit(user, "JOINER_REGISTERED", null, "Registered joiner " + p.name + " (" + id + ") in "
                + teamNames(p.teams, teams) + ", starting " + p.startDate);
        for (String manager : managers(p.teams, teams)) {
            events.notify(manager, "New joiner: " + p.name,
                    p.name + " (" + p.title + ") joins " + teamNames(p.teams, teams) + " on " + p.startDate
                            + ". They raise their joiner journey in the portal and you approve it.");
        }
        events.notify(id, "Welcome to the firm",
                "Your start date is " + p.startDate + ". Raise your joiner journey from the People Lifecycle catalogue "
                        + "so your laptop, access and inductions are ready.");
        register.publishAfterCommit();
        return PersonView.of(p);
    }

    /** Change a joiner's details before they start: a new start date, title or team. */
    @Transactional
    public PersonView update(String id, JoinerForm in, String user) {
        requireManage(user);
        Person p = joiner(id);
        Map<String, Object> teams = teams();
        LocalDate oldStart = p.startDate;
        List<String> oldTeams = List.copyOf(p.teams);
        apply(p, in, teams);
        p.updatedBy = user;
        p.updatedAt = clock.instant();
        List<String> changes = new ArrayList<>();
        if (!Objects.equals(oldStart, p.startDate)) {
            changes.add("start date " + oldStart + " -> " + p.startDate);
        }
        if (!oldTeams.equals(p.teams)) {
            changes.add("teams " + oldTeams + " -> " + p.teams);
        }
        people.save(p);
        events.audit(user, "JOINER_UPDATED", null, "Updated joiner " + p.name + " (" + id + ")"
                + (changes.isEmpty() ? "" : ": " + String.join(", ", changes)));
        if (!changes.isEmpty()) {
            for (String manager : managers(p.teams, teams)) {
                events.notify(manager, "Joiner changed: " + p.name, p.name + ": " + String.join(", ", changes));
            }
            events.notify(id, "Your joining details changed", String.join(", ", changes));
        }
        register.publishAfterCommit();
        return PersonView.of(p);
    }

    /** The offer fell through: the person drops out of every team and cannot start a journey. */
    @Transactional
    public PersonView withdraw(String id, String reason, String user) {
        requireManage(user);
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("REASON_REQUIRED", "Say why the joiner is withdrawn");
        }
        Person p = joiner(id);
        Map<String, Object> teams = teams();
        p.status = Person.Status.WITHDRAWN;
        p.note = truncate(reason.trim(), 500);
        p.updatedBy = user;
        p.updatedAt = clock.instant();
        people.save(p);
        events.audit(user, "JOINER_WITHDRAWN", null, "Withdrew joiner " + p.name + " (" + id + "): " + p.note);
        for (String manager : managers(p.teams, teams)) {
            events.notify(manager, "Joiner withdrawn: " + p.name, p.name + " will not be joining. " + p.note);
        }
        register.publishAfterCommit();
        return PersonView.of(p);
    }

    // ---- The HR system ----------------------------------------------------------------------

    /**
     * Upsert records from the HR system. Matched by employee number, then by username. A record
     * that fails validation is reported and skipped; the rest are applied.
     */
    @Transactional
    public ImportResult importRecords(List<HrRecord> records) {
        Map<String, Object> teams = teams();
        int created = 0, updated = 0, unchanged = 0;
        List<String> errors = new ArrayList<>();
        Instant now = clock.instant();
        for (HrRecord r : records == null ? List.<HrRecord>of() : records) {
            String label = r.username() == null ? String.valueOf(r.employeeId()) : r.username();
            try {
                String id = r.username() == null ? "" : r.username().trim().toLowerCase();
                if (!ID.matcher(id).matches()) {
                    throw ApiException.badRequest("BAD_USERNAME", "username is not valid");
                }
                Person p = r.employeeId() == null ? null : people.findByExternalId(r.employeeId()).orElse(null);
                if (p == null) {
                    p = people.findById(id).orElse(null);
                }
                if (p != null && !p.id.equals(id)) {
                    throw ApiException.badRequest("USERNAME_CHANGED",
                            "employee " + r.employeeId() + " is " + p.id + " in the portal; usernames cannot change");
                }
                // Validate everything before touching the stored record, so a rejected record
                // leaves nothing half-changed.
                String name = required(r.name(), "name", 120);
                String title = required(r.title(), "title", 120);
                String email = email(r.email());
                List<String> validTeams = validTeams(r.teams(), teams);
                Person.Status status = statusFromHr(r.status());
                if (status == Person.Status.JOINING && r.startDate() == null) {
                    throw ApiException.badRequest("START_DATE_REQUIRED", "a joiner needs a start date");
                }
                boolean isNew = p == null;
                if (isNew) {
                    p = new Person();
                    p.id = id;
                    p.createdBy = "peoplehub";
                    p.createdAt = now;
                }
                String before = isNew ? "" : fingerprint(p);
                p.name = name;
                p.title = title;
                p.email = email;
                p.teams = validTeams;
                p.status = status;
                p.startDate = r.startDate();
                p.leaveDate = r.leaveDate();
                p.externalId = r.employeeId();
                if (!isNew && before.equals(fingerprint(p)) && p.source == Person.Source.PEOPLEHUB) {
                    unchanged++;
                    continue;
                }
                p.source = Person.Source.PEOPLEHUB;
                if (!isNew) {
                    p.updatedBy = "peoplehub";
                    p.updatedAt = now;
                }
                people.save(p);
                if (isNew) {
                    created++;
                } else {
                    updated++;
                }
            } catch (ApiException e) {
                errors.add(label + ": " + e.getMessage());
            }
        }
        events.audit("peoplehub", "PEOPLE_SYNCED", null, "HR import: " + created + " created, " + updated
                + " updated, " + unchanged + " unchanged, " + errors.size() + " rejected");
        register.publishAfterCommit();
        return new ImportResult(created, updated, unchanged, errors);
    }

    /**
     * Joiners still "joining" well after their start date are marked active, so the register
     * does not keep them as joiners for ever when HR does not say otherwise.
     */
    @Scheduled(cron = "0 15 2 * * *", zone = "${portal.time-zone:Europe/London}")
    @Transactional
    public int activateStartedJoiners() {
        LocalDate cutoff = LocalDate.now(clock).minusDays(joiningGraceDays);
        List<Person> started = people.findByStatusAndStartDateBefore(Person.Status.JOINING, cutoff);
        for (Person p : started) {
            p.status = Person.Status.ACTIVE;
            p.updatedBy = OpaRegister.SYSTEM;
            p.updatedAt = clock.instant();
            people.save(p);
            events.audit(OpaRegister.SYSTEM, "JOINER_ACTIVATED", null,
                    p.name + " (" + p.id + ") started on " + p.startDate + " and is now active");
        }
        if (!started.isEmpty()) {
            register.publishAfterCommit();
        }
        return started.size();
    }

    // ---- Helpers --------------------------------------------------------------------------

    private void requireManage(String user) {
        if (user == null || user.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign in first");
        }
        opa.require(Map.of("action", "manage_people", "user", user));
    }

    private Person joiner(String id) {
        Person p = people.findById(id).orElseThrow(() -> ApiException.notFound("Person " + id));
        if (p.status != Person.Status.JOINING) {
            throw ApiException.conflict("NOT_A_JOINER", p.name + " is " + p.status.name().toLowerCase()
                    + "; only joiners who have not started can be changed here");
        }
        if (p.source == Person.Source.PEOPLEHUB) {
            throw ApiException.conflict("HR_OWNED", p.name + "'s record comes from the HR system; change it there");
        }
        return p;
    }

    private void apply(Person p, JoinerForm in, Map<String, Object> teams) {
        p.name = required(in.name(), "name", 120);
        p.title = required(in.title(), "title", 120);
        p.email = email(in.email());
        p.teams = validTeams(in.teams(), teams);
        LocalDate today = LocalDate.now(clock);
        if (in.startDate() == null) {
            throw ApiException.badRequest("START_DATE_REQUIRED", "Choose the start date");
        }
        if (in.startDate().isBefore(today.minusDays(START_DAYS_BEFORE))
                || in.startDate().isAfter(today.plusDays(START_DAYS_AFTER))) {
            throw ApiException.badRequest("BAD_START_DATE", "Start date must be within " + START_DAYS_BEFORE
                    + " days before or " + START_DAYS_AFTER + " days after today");
        }
        p.startDate = in.startDate();
    }

    private static String required(String value, String field, int max) {
        if (value == null || value.isBlank()) {
            throw ApiException.badRequest("FIELD_REQUIRED", field + " is required");
        }
        if (value.trim().length() > max) {
            throw ApiException.badRequest("FIELD_TOO_LONG", field + " must be at most " + max + " characters");
        }
        return value.trim();
    }

    private static String email(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String e = value.trim();
        if (e.length() > 200 || !EMAIL.matcher(e).matches()) {
            throw ApiException.badRequest("BAD_EMAIL", "email is not valid");
        }
        return e;
    }

    private static List<String> validTeams(List<String> in, Map<String, Object> teams) {
        Set<String> out = new LinkedHashSet<>();
        for (String t : in == null ? List.<String>of() : in) {
            if (t == null || t.isBlank()) {
                continue;
            }
            if (!teams.containsKey(t.trim())) {
                throw ApiException.badRequest("UNKNOWN_TEAM", "No team " + t.trim() + " in OPA");
            }
            out.add(t.trim());
        }
        if (out.isEmpty()) {
            throw ApiException.badRequest("TEAM_REQUIRED", "Choose at least one team");
        }
        return new ArrayList<>(out);
    }

    private static Person.Status statusFromHr(String status) {
        if (status == null) {
            throw ApiException.badRequest("BAD_STATUS", "status is required");
        }
        return switch (status.trim().toLowerCase()) {
            case "joining" -> Person.Status.JOINING;
            case "active" -> Person.Status.ACTIVE;
            case "left" -> Person.Status.LEFT;
            default -> throw ApiException.badRequest("BAD_STATUS", "status must be joining, active or left");
        };
    }

    private static Person.Status parseStatus(String status) {
        try {
            return Person.Status.valueOf(status.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("BAD_STATUS", "status must be one of joining, active, left, withdrawn");
        }
    }

    private static String fingerprint(Person p) {
        return String.join("|", String.valueOf(p.name), String.valueOf(p.title), String.valueOf(p.email),
                String.valueOf(p.teams), String.valueOf(p.status), String.valueOf(p.startDate),
                String.valueOf(p.leaveDate), String.valueOf(p.externalId));
    }

    /** OPA's data.teams. Fails with 503 if OPA is down: a team cannot be checked without it. */
    private Map<String, Object> teams() {
        return opa.query("teams", Map.of());
    }

    @SuppressWarnings("unchecked")
    private static Set<String> managers(List<String> ids, Map<String, Object> teams) {
        Set<String> out = new LinkedHashSet<>();
        for (String id : ids) {
            Object team = teams.get(id);
            if (team instanceof Map<?, ?> m && ((Map<String, Object>) m).get("l1") instanceof List<?> l1) {
                l1.forEach(x -> out.add(String.valueOf(x)));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static String teamNames(List<String> ids, Map<String, Object> teams) {
        return String.join(", ", ids.stream().map(id -> teams.get(id) instanceof Map<?, ?> m
                ? String.valueOf(((Map<String, Object>) m).getOrDefault("name", id)) : id).toList());
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
