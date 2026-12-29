package com.mishcon.portal.people;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PersonRepository extends JpaRepository<Person, String> {
    List<Person> findAllByOrderByNameAsc();

    List<Person> findByStatusOrderByStartDateAscNameAsc(Person.Status status);

    List<Person> findByStatusAndStartDateBefore(Person.Status status, LocalDate date);

    Optional<Person> findByExternalId(String externalId);
}
