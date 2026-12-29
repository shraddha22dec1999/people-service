package com.mishcon.portal.people;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The people register. Reached through the BFF: /api/v1/people/** goes here, except
 * GET /api/v1/people itself, which the BFF answers with everyone's journey status added.
 */
@RestController
@RequestMapping("/api/v1/people")
@Tag(name = "People register")
public class PeopleController {
    private final PeopleService service;
    private final OpaRegister register;

    public PeopleController(PeopleService service, OpaRegister register) {
        this.service = service;
        this.register = register;
    }

    public record Withdrawal(String reason) {}

    @Operation(summary = "Full records (People team and super admins). status: joining, active, left or withdrawn")
    @GetMapping("/records")
    public List<PeopleService.PersonView> records(@RequestParam(required = false) String status,
                                                  @RequestHeader("X-User") String user) {
        return service.records(user, status);
    }

    @Operation(summary = "Register a joiner before their first day (People team and super admins)")
    @PostMapping("/joiners")
    @ResponseStatus(HttpStatus.CREATED)
    public PeopleService.PersonView register(@RequestBody PeopleService.JoinerForm in,
                                             @RequestHeader("X-User") String user) {
        return service.register(in, user);
    }

    @Operation(summary = "Change a joiner's details before they start")
    @PutMapping("/joiners/{id}")
    public PeopleService.PersonView update(@PathVariable String id, @RequestBody PeopleService.JoinerForm in,
                                           @RequestHeader("X-User") String user) {
        return service.update(id, in, user);
    }

    @Operation(summary = "Withdraw a joiner whose offer fell through")
    @PostMapping("/joiners/{id}/withdraw")
    public PeopleService.PersonView withdraw(@PathVariable String id, @RequestBody Withdrawal in,
                                             @RequestHeader("X-User") String user) {
        return service.withdraw(id, in == null ? null : in.reason(), user);
    }

    /** Service-to-service: everyone. The BFF only forwards /internal with the shared token. */
    @GetMapping("/internal/all")
    public List<PeopleService.PersonView> everyone() {
        return service.everyone();
    }

    /** The HR system's feed (PeopleHub). Run by an integration job, never by a person. */
    @PostMapping("/internal/import")
    public PeopleService.ImportResult importRecords(@RequestBody List<PeopleService.HrRecord> records) {
        return service.importRecords(records);
    }

    /** Publish the register to OPA now, for example right after OPA restarted. */
    @PostMapping("/internal/publish")
    public java.util.Map<String, Boolean> publish() {
        return java.util.Map.of("published", register.publish());
    }
}
