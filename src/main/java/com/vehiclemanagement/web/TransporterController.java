package com.vehiclemanagement.web;

import com.vehiclemanagement.domain.Transporter;
import com.vehiclemanagement.security.Principal;
import com.vehiclemanagement.service.TransporterService;
import com.vehiclemanagement.web.dto.TransporterDtos;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * The transport contacts the desk already knows. Open to any signed-in user, like lanes: the
 * people working Intake are the ones who know who a number belongs to.
 *
 * <p>Intake reads this list to mark an incoming number; see {@code IntakeService}.
 */
@RestController
@RequestMapping("/api/transporters")
public class TransporterController {

    private static final Sorts.Builder SORTS = Sorts
            .allowing("name", "name")
            .and("firm_name", "firm_name")
            .and("created_at", "created_at")
            .and("id", "id");

    private final TransporterService transporters;

    public TransporterController(TransporterService transporters) {
        this.transporters = transporters;
    }

    @Operation(summary = "Transporters",
            description = "`q` matches the name, the firm and any of the numbers, partial and ignoring "
                    + "case. Retired ones are listed only when `active` is left out.")
    @GetMapping
    public PageResponse<TransporterDtos.Detail> list(
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "active", required = false) Boolean active,
            @RequestParam(name = "page", required = false) Integer page,
            @RequestParam(name = "page_size", required = false) Integer pageSize,
            @RequestParam(name = "sort", required = false) String sort) {
        var found = transporters.list(q, active,
                PageParams.of(page, pageSize, SORTS.resolve(sort)));
        // One query for every number on the page, not one per row.
        var numbers = transporters.numbersFor(
                found.getContent().stream().map(Transporter::getId).toList());
        return PageResponse.of(found,
                t -> TransporterDtos.Detail.from(t, numbers.getOrDefault(t.getId(), List.of())));
    }

    @GetMapping("/{id}")
    public TransporterDtos.Detail get(@PathVariable long id) {
        return detail(transporters.get(id));
    }

    @Operation(summary = "Add a transporter",
            description = "A name and at least one 10-digit mobile are required, and `mobiles` "
                    + "takes up to four. A number may belong to only one transporter: a second "
                    + "record holding it is a 409 naming the first.")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TransporterDtos.Detail create(@AuthenticationPrincipal Jwt jwt,
                                         @Valid @RequestBody TransporterDtos.SaveRequest request) {
        return detail(transporters.create(request.toRequest(), Principal.username(jwt)));
    }

    @PutMapping("/{id}")
    public TransporterDtos.Detail update(@PathVariable long id,
                                         @Valid @RequestBody TransporterDtos.SaveRequest request) {
        return detail(transporters.update(id, request.toRequest()));
    }

    @Operation(summary = "Retire a transporter",
            description = "Kept rather than deleted. A retired transporter's numbers are no "
                    + "longer marked at Intake; restoring brings them back.")
    @PostMapping("/{id}/retire")
    public TransporterDtos.Detail retire(@PathVariable long id) {
        return detail(transporters.retire(id));
    }

    @PostMapping("/{id}/restore")
    public TransporterDtos.Detail restore(@PathVariable long id) {
        return detail(transporters.restore(id));
    }

    private TransporterDtos.Detail detail(Transporter t) {
        return TransporterDtos.Detail.from(t,
                transporters.numbersFor(List.of(t.getId())).getOrDefault(t.getId(), List.of()));
    }
}
