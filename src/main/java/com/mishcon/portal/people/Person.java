package com.mishcon.portal.people;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OrderColumn;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * One person the firm employs, is about to employ, or employed. The id is the sign-in name
 * (the SSO username claim) that every other service and OPA use.
 */
@Entity
@Table(name = "people")
public class Person {
    /** JOINING: offer accepted, not started or still onboarding. WITHDRAWN: the offer fell through. */
    public enum Status { JOINING, ACTIVE, LEFT, WITHDRAWN }

    /** Where the record came from. Records from the HR system win over portal edits. */
    public enum Source { SEED, PORTAL, PEOPLEHUB }

    @Id
    @Column(length = 64)
    String id;

    @Column(nullable = false, length = 120)
    String name;

    @Column(length = 200)
    String email;

    @Column(nullable = false, length = 120)
    String title;

    /** Portal team ids (keys of data.teams in OPA). They decide the person's L1 and L2. */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "person_teams", joinColumns = @JoinColumn(name = "person_id"))
    @OrderColumn(name = "position")
    @Column(name = "team_id", length = 64, nullable = false)
    List<String> teams = new ArrayList<>();

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    Status status;

    LocalDate startDate;

    LocalDate leaveDate;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    Source source;

    /** The HR system's employee number, once the record comes from there. */
    @Column(length = 64, unique = true)
    String externalId;

    /** Why a joiner was withdrawn, or other HR notes. */
    @Column(length = 500)
    String note;

    @Column(nullable = false, length = 64)
    String createdBy;

    @Column(nullable = false)
    Instant createdAt;

    @Column(length = 64)
    String updatedBy;

    Instant updatedAt;

    @Version
    long version;

    /** Only people who work here (or are about to) count as team members. */
    boolean inTeams() {
        return status == Status.JOINING || status == Status.ACTIVE;
    }
}
