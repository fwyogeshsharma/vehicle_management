package com.vehiclemanagement.service;

import com.vehiclemanagement.domain.Transporter;
import com.vehiclemanagement.exception.ApiException;
import com.vehiclemanagement.exception.ConstraintErrors;
import com.vehiclemanagement.exception.FieldValidationException;
import com.vehiclemanagement.repo.TransporterRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Transporters: the contacts whose numbers Intake should recognise.
 *
 * <p><b>A number belongs to one transporter, and a transporter has up to four.</b> Intake marks
 * an incoming number with the transporter it matches, so two records holding the same number
 * would make that mark ambiguous. Both rules are in the database (changeset 036); the checks here
 * exist to say which number is wrong, and whose it already is, in words.
 */
@Service
public class TransporterService {

    /** The most numbers one transporter may have. Also what the table's position CHECK allows. */
    public static final int MAX_NUMBERS = 4;

    private static final Logger log = LoggerFactory.getLogger(TransporterService.class);

    private final TransporterRepository transporters;

    public TransporterService(TransporterRepository transporters) {
        this.transporters = transporters;
    }

    /**
     * What a caller may say about a transporter. Only the name and the first number matter.
     *
     * <p>{@code mobiles} is kept in the order sent, and a blank entry is skipped, so a form with
     * four boxes can send all four. An error names the box it came from by its place in this list.
     */
    public record Request(String name, String firmName, List<String> mobiles,
                          String address, String notes) {
    }

    @Transactional(readOnly = true)
    public Page<Transporter> list(String q, Boolean active, Pageable pageable) {
        String like = Normalizer.clean(q) == null ? null : "%" + q.trim() + "%";
        return transporters.search(like, active, pageable);
    }

    @Transactional(readOnly = true)
    public Transporter get(long id) {
        return transporters.findById(id).orElseThrow(
                () -> new ApiException.NotFound("Transporter " + id + " not found."));
    }

    /** The numbers of each of these transporters, in the order they were listed. */
    @Transactional(readOnly = true)
    public Map<Long, List<String>> numbersFor(Collection<Long> ids) {
        Map<Long, List<String>> byId = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return byId;
        }
        transporters.numbersOf(ids).forEach(h ->
                byId.computeIfAbsent(h.getTransporterId(), k -> new ArrayList<>())
                        .add(h.getMobile()));
        return byId;
    }

    @Transactional
    public Transporter create(Request req, String actor) {
        Transporter t = new Transporter(null);
        List<String> numbers = apply(t, req, -1);
        t.setRecordedBy(actor);
        Transporter saved = ConstraintErrors.translating(() -> transporters.saveAndFlush(t));
        replaceNumbers(saved.getId(), numbers);
        log.info("transporter {} recorded by {}", saved.getId(), actor);
        return saved;
    }

    @Transactional
    public Transporter update(long id, Request req) {
        Transporter t = get(id);
        List<String> numbers = apply(t, req, id);
        Transporter saved = ConstraintErrors.translating(() -> transporters.saveAndFlush(t));
        replaceNumbers(id, numbers);
        return saved;
    }

    /** Retired, never deleted: it stops being matched, and can be put back. */
    @Transactional
    public Transporter retire(long id) {
        Transporter t = get(id);
        t.setActive(false);
        return t;
    }

    @Transactional
    public Transporter restore(long id) {
        Transporter t = get(id);
        t.setActive(true);
        return t;
    }

    private List<String> apply(Transporter t, Request req, long exceptId) {
        String name = Normalizer.clean(req.name());
        if (name == null) {
            throw new FieldValidationException("name", "A transporter needs a name.");
        }
        List<String> numbers = cleanNumbers(req.mobiles());
        for (int i = 0; i < numbers.size(); i++) {
            String number = numbers.get(i);
            transporters.findOtherHolding(number, exceptId).ifPresent(other -> {
                throw new ApiException.Conflict(number + " already belongs to transporter "
                        + other.getName() + (other.isActive() ? "." : ", who is retired. "
                        + "Restore them instead."));
            });
        }
        t.setName(name);
        t.setFirmName(Normalizer.clean(req.firmName()));
        t.setAddress(Normalizer.clean(req.address()));
        t.setNotes(Normalizer.clean(req.notes()));
        return numbers;
    }

    /**
     * The numbers as 10 digits, in order, blanks skipped. A bad one is reported against its own
     * place in the list ({@code mobiles[2]}), so a form can put the message beside the box.
     */
    private static List<String> cleanNumbers(List<String> raw) {
        List<String> out = new ArrayList<>();
        List<Integer> placedAt = new ArrayList<>();
        List<String> sent = raw == null ? List.of() : raw;
        for (int i = 0; i < sent.size(); i++) {
            String one = sent.get(i);
            if (one == null || one.isBlank()) {
                continue;
            }
            String number = Normalizer.mobile(one, "mobiles[" + i + "]");
            int first = out.indexOf(number);
            if (first >= 0) {
                throw new FieldValidationException("mobiles[" + i + "]",
                        "Already entered as mobile " + (placedAt.get(first) + 1) + ".");
            }
            out.add(number);
            placedAt.add(i);
        }
        if (out.isEmpty()) {
            throw new FieldValidationException("mobiles[0]",
                    "A transporter needs at least one number.");
        }
        if (out.size() > MAX_NUMBERS) {
            throw new FieldValidationException("mobiles",
                    "A transporter can have at most " + MAX_NUMBERS + " numbers.");
        }
        return out;
    }

    /** Deleted and re-inserted straight away; see {@link TransporterRepository#deleteNumbers}. */
    private void replaceNumbers(long id, List<String> numbers) {
        ConstraintErrors.translating(() -> {
            transporters.deleteNumbers(id);
            for (int i = 0; i < numbers.size(); i++) {
                transporters.insertNumber(id, i + 1, numbers.get(i));
            }
            return null;
        });
    }
}
