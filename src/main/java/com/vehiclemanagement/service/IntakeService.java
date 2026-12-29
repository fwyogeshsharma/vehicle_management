package com.vehiclemanagement.service;

import com.vehiclemanagement.config.VehicleManagementProperties;
import com.vehiclemanagement.domain.BodyType;
import com.vehiclemanagement.domain.Company;
import com.vehiclemanagement.domain.IntakeNote;
import com.vehiclemanagement.domain.ProcessingStatus;
import com.vehiclemanagement.domain.ReviewStatus;
import com.vehiclemanagement.domain.Vehicle;
import com.vehiclemanagement.domain.VehicleIntake;
import com.vehiclemanagement.exception.ApiException;
import com.vehiclemanagement.exception.FieldValidationException;
import com.vehiclemanagement.repo.BodyTypeRepository;
import com.vehiclemanagement.repo.IntakeNoteRepository;
import com.vehiclemanagement.repo.CapacityRepository;
import com.vehiclemanagement.domain.Capacity;
import com.vehiclemanagement.repo.CompanyRepository;
import com.vehiclemanagement.repo.TransporterRepository;
import com.vehiclemanagement.repo.UserRepository;
import com.vehiclemanagement.repo.VehicleIntakeRepository;
import com.vehiclemanagement.repo.VehicleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Photos from the field: taking them in, and turning what comes back into vehicles.
 *
 * <p><b>This service no longer hands work to the OCR worker.</b> The worker polls
 * {@code vehicle_intake} over its own PostgreSQL connection and writes the {@code ocr_*} columns
 * and {@link ProcessingStatus} itself; the claim and the staleness reclaim live in
 * {@code vehicleManagementOcr/ocr/db.py}. What is left here is the two human ends: the field
 * executive uploading, and the CSR completing.
 *
 * <p><b>That worker never retries a failure.</b> One failed attempt marks the row FAILED and no
 * poll will pick it up again, so {@link #retry} is the only route back into the queue — and a
 * person has to ask for it.
 *
 * <p>Nothing here writes to {@code vehicles} directly. Completion calls
 * {@link VehicleService#intake} — the one code path that already knows a company's truck may
 * only be driven by its own people, that the driver must be hired before being assigned, and
 * that locations land on the company or the vehicle depending on who owns it. Duplicating any
 * of that here is how the two paths drift.
 */
@Service
public class IntakeService {

    private static final Logger log = LoggerFactory.getLogger(IntakeService.class);

    /**
     * A slice of the worklist, named for what a CSR is actually asking.
     *
     * <p>Each is a pair of coordinates on the two independent status axes — which is the reason
     * the axes are separate. {@link #FAILED} is the case a single-column design could not
     * express: OCR gave up, so there is nothing machine-read to show, but the photo is still
     * there and a human can very often read the plate off it perfectly well.
     */
    public enum Tab {
        /** OCR is finished and nobody has rung the driver yet. The queue that matters. */
        TO_CALL,
        /** Still with the machine. */
        WAITING,
        /** OCR gave up. Workable by hand, and the only tab where Read again appears. */
        FAILED,
        /** A vehicle came out of it. */
        COMPLETED,
        /** Rejected by a CSR. */
        DISCARDED,
        /**
         * Everything still open, newest first: waiting, failed and to-call alike. A row that has
         * become a vehicle (or was rejected) has left the worklist and lives under its own tab.
         */
        ALL
    }

    private final VehicleIntakeRepository intakes;
    private final VehicleRepository vehicles;
    private final VehicleService vehicleService;
    private final ImageStore images;
    private final VehicleManagementProperties.Intake config;
    // Read-only, and only for the duplicate preview. Writes to either still go through
    // VehicleService.intake, so there remains exactly one path that creates a driver or company.
    private final CompanyRepository companies;
    private final UserRepository users;
    private final BodyTypeRepository bodyTypes;
    private final CapacityRepository capacities;
    private final IntakeNoteRepository noteLog;
    // Read-only: the contacts whose numbers are marked on the worklist.
    private final TransporterRepository transporters;

    public IntakeService(VehicleIntakeRepository intakes, VehicleRepository vehicles,
                         VehicleService vehicleService, ImageStore images,
                         VehicleManagementProperties properties,
                         CompanyRepository companies, UserRepository users,
                         BodyTypeRepository bodyTypes, CapacityRepository capacities,
                         IntakeNoteRepository noteLog, TransporterRepository transporters) {
        this.intakes = intakes;
        this.vehicles = vehicles;
        this.vehicleService = vehicleService;
        this.images = images;
        this.config = properties.getIntake();
        this.companies = companies;
        this.users = users;
        this.bodyTypes = bodyTypes;
        this.capacities = capacities;
        this.noteLog = noteLog;
        this.transporters = transporters;
    }

    // ── the remarks log ─────────────────────────────────────────────────────────

    /** One row's remarks, oldest first. */
    public List<IntakeNote> notesOf(long intakeId) {
        return noteLog.findByIntakeIdOrderByCreatedAtAscIdAsc(intakeId);
    }

    /** The remarks of every row on a page, in one query. */
    public Map<Long, List<IntakeNote>> notesFor(Collection<Long> intakeIds) {
        if (intakeIds.isEmpty()) {
            return Map.of();
        }
        return noteLog.findByIntakeIdInOrderByCreatedAtAscIdAsc(intakeIds).stream()
                .collect(java.util.stream.Collectors.groupingBy(IntakeNote::getIntakeId));
    }

    // -- who added how many (admin report) ------------------------------------------

    /** Days are cut in this zone unless the caller names one; the desk works on Indian time. */
    private static final String REPORT_ZONE = "Asia/Kolkata";

    private static String reportZone(String tz) {
        if (tz == null || tz.isBlank()) {
            return REPORT_ZONE;
        }
        try {
            return java.time.ZoneId.of(tz.trim()).getId();
        } catch (RuntimeException e) {
            throw new FieldValidationException("tz", "Not a time zone, e.g. Asia/Kolkata.");
        }
    }

    @Transactional(readOnly = true)
    public List<VehicleIntakeRepository.UploaderTotal> uploaders() {
        return intakes.uploaderTotals();
    }

    @Transactional(readOnly = true)
    public List<VehicleIntakeRepository.DayCount> dailyCounts(long userId, String tz) {
        return intakes.dailyCounts(userId, reportZone(tz));
    }

    @Transactional(readOnly = true)
    public List<VehicleIntake> entriesOn(long userId, java.time.LocalDate day, String tz) {
        return intakes.entriesOn(userId, day.toString(), reportZone(tz));
    }

    /** Adds one dated remark. Blank adds nothing; the log is append-only. */
    private void addNote(long intakeId, String text, String actor) {
        String clean = Normalizer.clean(text);
        if (clean == null) {
            return;
        }
        if (clean.length() > 1000) {
            throw new FieldValidationException("notes", "A note can be at most 1000 characters.");
        }
        noteLog.saveAndFlush(new IntakeNote(intakeId, clean, actor));
    }

    private static final java.time.format.DateTimeFormatter NOTE_STAMP =
            java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm", java.util.Locale.ENGLISH);

    /**
     * The log as the single text a vehicle carries ({@code vehicles.notes}, 2000 characters):
     * one dated line per remark. When it would not fit, the OLDEST lines are left out of the
     * vehicle's copy rather than refusing the save — the full log stays on the intake.
     */
    static String vehicleNotesFrom(List<IntakeNote> notes, java.time.ZoneId zone) {
        if (notes.isEmpty()) {
            return null;
        }
        java.util.ArrayDeque<String> kept = new java.util.ArrayDeque<>();
        int length = 0;
        for (int i = notes.size() - 1; i >= 0; i--) {
            IntakeNote n = notes.get(i);
            String line = "[" + NOTE_STAMP.format(n.getCreatedAt().atZoneSameInstant(zone)) + "] "
                    + n.getBody();
            if (length + line.length() + 1 > 2000) {
                break;
            }
            kept.addFirst(line);
            length += line.length() + 1;
        }
        return kept.isEmpty() ? null : String.join("\n", kept);
    }

    public VehicleIntake get(long id) {
        return intakes.findById(id).orElseThrow(
                () -> new ApiException.NotFound("Intake " + id + " not found."));
    }

    public Page<VehicleIntake> list(Tab tab, Pageable pageable) {
        return switch (tab == null ? Tab.TO_CALL : tab) {
            case TO_CALL -> intakes.findByReviewStatusAndProcessingStatusInOrderByCreatedAtAsc(
                    ReviewStatus.PENDING, List.of(ProcessingStatus.DONE), pageable);
            case WAITING -> intakes.findByReviewStatusAndProcessingStatusInOrderByCreatedAtAsc(
                    ReviewStatus.PENDING,
                    List.of(ProcessingStatus.QUEUED, ProcessingStatus.PROCESSING), pageable);
            case FAILED -> intakes.findByReviewStatusAndProcessingStatusInOrderByCreatedAtAsc(
                    ReviewStatus.PENDING, List.of(ProcessingStatus.FAILED), pageable);
            case COMPLETED -> intakes.findByReviewStatusOrderByCreatedAtDesc(
                    ReviewStatus.COMPLETED, pageable);
            case DISCARDED -> intakes.findByReviewStatusOrderByCreatedAtDesc(
                    ReviewStatus.DISCARDED, pageable);
            case ALL -> intakes.findByReviewStatusOrderByCreatedAtDesc(
                    ReviewStatus.PENDING, pageable);
        };
    }

    /**
     * As {@link #list(Tab, Pageable)}, narrowed by registration number and/or location.
     *
     * <p>With neither given this is exactly {@link #list(Tab, Pageable)}. Same tabs, same
     * orderings: a search narrows the queue, it does not reorder it.
     */
    public Page<VehicleIntake> list(Tab tab, String plate, String location, Pageable pageable) {
        String platePattern = platePattern(plate);
        String locationPattern = containsPattern(location);
        if (platePattern == null && locationPattern == null) {
            return list(tab, pageable);
        }
        Tab t = tab == null ? Tab.TO_CALL : tab;
        return intakes.search(reviewOf(t), processingOf(t), platePattern, locationPattern,
                oldestFirst(t), pageable);
    }

    /** As {@link #count(Tab)}, under the same filters as {@link #list(Tab, String, String, Pageable)}. */
    public long count(Tab tab, String plate, String location) {
        String platePattern = platePattern(plate);
        String locationPattern = containsPattern(location);
        if (platePattern == null && locationPattern == null) {
            return count(tab);
        }
        Tab t = tab == null ? Tab.TO_CALL : tab;
        return intakes.countSearch(reviewOf(t), processingOf(t), platePattern, locationPattern);
    }

    // A tab's two coordinates, for the native search. Must agree with list(Tab, Pageable).

    private static String reviewOf(Tab tab) {
        return switch (tab) {
            case TO_CALL, WAITING, FAILED -> ReviewStatus.PENDING.name();
            case COMPLETED -> ReviewStatus.COMPLETED.name();
            case DISCARDED -> ReviewStatus.DISCARDED.name();
            case ALL -> ReviewStatus.PENDING.name();
        };
    }

    private static String processingOf(Tab tab) {
        return switch (tab) {
            case TO_CALL -> ProcessingStatus.DONE.name();
            case WAITING -> ProcessingStatus.QUEUED.name() + "," + ProcessingStatus.PROCESSING.name();
            case FAILED -> ProcessingStatus.FAILED.name();
            case COMPLETED, DISCARDED, ALL -> null;
        };
    }

    private static boolean oldestFirst(Tab tab) {
        return tab == Tab.TO_CALL || tab == Tab.WAITING || tab == Tab.FAILED;
    }

    /**
     * A plate search as a LIKE pattern over {@code [A-Z0-9]} only, so "mh 12-ab" finds MH12AB.
     * Null when nothing searchable is left.
     */
    private static String platePattern(String plate) {
        if (plate == null) {
            return null;
        }
        String reduced = plate.toUpperCase().replaceAll("[^A-Z0-9]", "");
        return reduced.isEmpty() ? null : "%" + reduced + "%";
    }

    /** A free-text "contains" pattern, with LIKE's own wildcards taken literally. */
    private static String containsPattern(String text) {
        String clean = Normalizer.clean(text);
        if (clean == null) {
            return null;
        }
        return "%" + clean.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    public long count(Tab tab) {
        return switch (tab == null ? Tab.TO_CALL : tab) {
            case TO_CALL -> intakes.countByReviewStatusAndProcessingStatusIn(
                    ReviewStatus.PENDING, List.of(ProcessingStatus.DONE));
            case WAITING -> intakes.countByReviewStatusAndProcessingStatusIn(
                    ReviewStatus.PENDING,
                    List.of(ProcessingStatus.QUEUED, ProcessingStatus.PROCESSING));
            case FAILED -> intakes.countByReviewStatusAndProcessingStatusIn(
                    ReviewStatus.PENDING, List.of(ProcessingStatus.FAILED));
            case COMPLETED -> intakes.countByReviewStatus(ReviewStatus.COMPLETED);
            case DISCARDED -> intakes.countByReviewStatus(ReviewStatus.DISCARDED);
            case ALL -> intakes.countByReviewStatus(ReviewStatus.PENDING);
        };
    }

    // ── the field executive's end ───────────────────────────────────────────────

    /**
     * Accept photos of one truck.
     *
     * <p><b>The bytes are written before the row is inserted.</b> The ordering is the whole
     * reason {@code image_keys} can be NOT NULL, and it matters now that the worker polls the
     * table directly: FreightDesk inserts a QUEUED row first and attaches its keys a moment
     * later, which is harmless when an in-process queue hands the id over at the very end, but
     * here it would let a worker claim a row whose photos do not exist yet and fail it for
     * "photos no longer available".
     *
     * <p>The cost of this ordering is the mirror-image failure: a crash after the bytes land and
     * before the insert commits leaves orphan objects nobody will look for. That is the cheaper
     * of the two — an unreferenced object costs storage, a phantom queue entry costs a report.
     * The key's date prefix is what makes sweeping them a single operation later.
     */
    /**
     * Everything a field report claims, as one value.
     *
     * <p>A record rather than fifteen parameters because the mobile app's contract keeps
     * growing sideways and a positional argument list of this width is where a caller
     * eventually swaps two strings of the same type and nothing complains.
     *
     * <p>Every field is optional. <b>Only the photos are required</b>, which is the whole
     * premise: a reporter who can photograph a truck but cannot read anything off it has still
     * done something useful.
     */
    public record Report(String plate, String mobile, String company, String reportedBy,
                         String reporterMobile, OffsetDateTime capturedAt,
                         String location, Double latitude, Double longitude,
                         String driverName, String loadedStatus, Long bodyTypeId,
                         String materialType, Short noOfWheels, String axleType,
                         Long capacityId, String companyMobile,
                         List<Map<String, Object>> places) {

        /** The nine fields the CSR-facing upload endpoint sends; the app-only ones stay null. */
        public static Report of(String plate, String mobile, String company, String reportedBy,
                                String reporterMobile, OffsetDateTime capturedAt,
                                String location, Double latitude, Double longitude) {
            return new Report(plate, mobile, company, reportedBy, reporterMobile, capturedAt,
                    location, latitude, longitude, null, null, null, null, null, null, null, null,
                    null);
        }

        /** As {@link #of}, plus the driver's name. */
        public Report withDriverName(String driverName) {
            return new Report(plate, mobile, company, reportedBy, reporterMobile, capturedAt,
                    location, latitude, longitude, driverName, loadedStatus, bodyTypeId,
                    materialType, noOfWheels, axleType, capacityId, companyMobile, places);
        }

        /** As {@link #of}, plus the company's own number. */
        public Report withCompanyMobile(String companyMobile) {
            return new Report(plate, mobile, company, reportedBy, reporterMobile, capturedAt,
                    location, latitude, longitude, driverName, loadedStatus, bodyTypeId,
                    materialType, noOfWheels, axleType, capacityId, companyMobile, places);
        }

        /** As above, plus a capacity pick-list id (unknown or retired ids are dropped later). */
        public Report withCapacityId(Long capacityId) {
            return new Report(plate, mobile, company, reportedBy, reporterMobile, capturedAt,
                    location, latitude, longitude, driverName, loadedStatus, bodyTypeId,
                    materialType, noOfWheels, axleType, capacityId, companyMobile, places);
        }

        /** As above, plus the routes as a JSON string: {@code [{"state_id":1,"city_id":null}]}. */
        public Report withPlaces(String placesJson) {
            return new Report(plate, mobile, company, reportedBy, reporterMobile, capturedAt,
                    location, latitude, longitude, driverName, loadedStatus, bodyTypeId,
                    materialType, noOfWheels, axleType, capacityId, companyMobile,
                    parsePlaces(placesJson));
        }
    }

    /**
     * The routes from a multipart text field, as the same {@code [{state_id, city_id|null}]} shape
     * the CSR's correction stores in {@code edited_places}.
     *
     * <p><b>Never throws.</b> Like every other field on the upload, a malformed value costs us
     * that field and not the photos: unparseable JSON yields no places, and an entry with no
     * numeric {@code state_id} is skipped. Whether the ids name real rows is decided at
     * completion, where the places become real {@code *_x_location} rows.
     */
    static List<Map<String, Object>> parsePlaces(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            for (com.fasterxml.jackson.databind.JsonNode n
                    : new com.fasterxml.jackson.databind.ObjectMapper().readTree(json)) {
                com.fasterxml.jackson.databind.JsonNode state =
                        n.has("state_id") ? n.get("state_id") : n.get("stateId");
                com.fasterxml.jackson.databind.JsonNode city =
                        n.has("city_id") ? n.get("city_id") : n.get("cityId");
                if (state == null || !state.canConvertToLong()) {
                    continue;
                }
                Map<String, Object> place = new java.util.LinkedHashMap<>();
                place.put("state_id", state.asLong());
                place.put("city_id", city != null && city.canConvertToLong() ? city.asLong() : null);
                // What the driver quoted, if a number and not negative. Anything else is dropped
                // rather than failing the upload: a bad price must not cost the photos.
                com.fasterxml.jackson.databind.JsonNode price = n.get("price");
                if (price != null && price.isNumber() && price.decimalValue().signum() >= 0) {
                    place.put("price", price.decimalValue());
                }
                out.add(place);
            }
        } catch (Exception notJson) {
            return null;
        }
        return out;
    }

    @Transactional
    public VehicleIntake upload(List<MultipartFile> files, String reportedPlate,
                                String reportedMobile, String reportedCompany, String reportedBy,
                                String reporterMobile, OffsetDateTime capturedAt,
                                String location, Double latitude, Double longitude) {
        return upload(files, Report.of(reportedPlate, reportedMobile, reportedCompany,
                reportedBy, reporterMobile, capturedAt, location, latitude, longitude));
    }

    /** How many photos one report may carry. Exposed so the app-facing controller can answer
     *  a too-large batch with the 400 that contract specifies, rather than this service's 422. */
    public int maxImages() {
        return config.getMaxImages();
    }

    @Transactional
    public VehicleIntake upload(List<MultipartFile> files, Report report) {
        return upload(files, report, null);
    }

    /**
     * As {@link #upload(List, Report)}, recording which account sent it.
     *
     * <p>{@code uploadedBy} is a separate argument rather than a {@link Report} field because it
     * is not part of the report: it comes from the bearer token, never from the body.
     */
    @Transactional
    public VehicleIntake upload(List<MultipartFile> files, Report report, Long uploadedBy) {
        String reportedPlate = report.plate();
        String reportedCompany = report.company();
        String reportedBy = report.reportedBy();
        String reporterMobile = report.reporterMobile();
        OffsetDateTime capturedAt = report.capturedAt();
        String location = report.location();
        Double latitude = report.latitude();
        Double longitude = report.longitude();
        if (files == null) {
            files = List.of();
        }
        if (files.size() > config.getMaxImages()) {
            throw new FieldValidationException("images",
                    "At most " + config.getMaxImages() + " photos per truck.");
        }

        // Independent of the row id, precisely so the bytes can be stored first.
        String uploadId = UUID.randomUUID().toString();
        long maxBytes = (long) config.getMaxImageMb() * 1024 * 1024;

        List<String> keys = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) {
            MultipartFile file = files.get(i);
            if (file.isEmpty()) {
                continue;
            }
            if (file.getSize() > maxBytes) {
                throw new FieldValidationException("images",
                        "Photo " + (i + 1) + " is larger than " + config.getMaxImageMb() + " MB.");
            }
            String key = images.keyFor(uploadId, i, extensionOf(file.getOriginalFilename()));
            try {
                images.put(key, file.getBytes(), file.getContentType());
            } catch (IOException e) {
                throw new ApiException(500, "Could not read the uploaded photo.");
            }
            keys.add(key);
        }

        VehicleIntake intake = new VehicleIntake(keys);
        if (keys.isEmpty()) {
            intake.markNothingToRead();
        }
        intake.setReportedPlate(Normalizer.clean(reportedPlate));
        intake.setReportedMobile(reportedDigits(report.mobile()));
        intake.setReportedCompany(Normalizer.clean(reportedCompany));
        intake.setReportedCompanyMobile(reportedDigits(report.companyMobile()));
        intake.setReportedBy(Normalizer.clean(reportedBy));
        intake.setReporterMobile(Normalizer.optionalMobile(reporterMobile, "reporter_mobile"));
        intake.setUploadedBy(uploadedBy);
        intake.setCapturedAt(capturedAt == null ? OffsetDateTime.now() : capturedAt);
        intake.setLocation(Normalizer.clean(location));
        intake.setLatitude(latitude);
        intake.setLongitude(longitude);
        intake.setReportedDriverName(Normalizer.clean(report.driverName()));
        intake.setReportedLoadedStatus(Normalizer.clean(report.loadedStatus()));
        intake.setBodyTypeId(activeBodyTypeOrNull(report.bodyTypeId()));
        intake.setCapacityId(activeCapacityOrNull(report.capacityId()));
        intake.setReportedMaterialType(Normalizer.clean(report.materialType()));
        intake.setReportedNoOfWheels(wheelsInRange(report.noOfWheels()));
        intake.setReportedAxleType(Normalizer.clean(report.axleType()));
        if (report.places() != null && !report.places().isEmpty()) {
            intake.setEditedPlaces(report.places());
        }

        VehicleIntake saved = intakes.saveAndFlush(intake);
        log.info("intake {} accepted with {} photo(s), {}", saved.getId(), keys.size(),
                keys.isEmpty() ? "no OCR needed" : "QUEUED for OCR");
        return saved;
    }

    /**
     * The upload link's minimum: a photo to look at or a number to ring. Without either the desk
     * has an entry it can do nothing with.
     *
     * <p>A number, when typed, must pass the same {@link Normalizer#mobile} rule that creating a
     * vehicle applies (10 digits starting 6-9, after any +91 or leading 0), with or without
     * photos: the sender is still on the form and can fix it.
     *
     * @return the 10 digits to store, or null when no number was typed
     */
    public String requireSomethingToWorkFrom(List<MultipartFile> files, String mobile) {
        boolean typed = mobile != null && !mobile.isBlank();
        String digits = Normalizer.optionalMobile(mobile, "reported_mobile");
        boolean hasPhoto = files != null && files.stream().anyMatch(f -> !f.isEmpty());
        if (!typed && !hasPhoto) {
            throw new FieldValidationException("reported_mobile",
                    "Add a photo or a mobile number before sending.");
        }
        return digits;
    }

    /**
     * The reporter's number, canonical where possible and verbatim where not.
     *
     * <p><b>This never throws.</b> {@link Normalizer#mobile} does, and using it here meant a
     * misread digit returned 400 and the photos were discarded — for the one field OCR is
     * about to read off the truck anyway. The mobile app has always been permitted to send an
     * unusable number; the report is stored either way and the CSR judges it against the photo.
     *
     * <p>Anything longer than the column is not a phone number by any reading, so it is
     * dropped rather than truncated: a truncated number looks dialable and is not.
     */
    /**
     * The id the app sent, if it names an active body type; else null.
     * Dropped rather than rejected: an id from a stale pick list must not cost us the photo.
     */
    private Long activeBodyTypeOrNull(Long id) {
        return id == null ? null
                : bodyTypes.findById(id).filter(BodyType::isActive).map(BodyType::getId).orElse(null);
    }

    /** As {@link #activeBodyTypeOrNull}, for the capacities pick list. */
    private Long activeCapacityOrNull(Long id) {
        return id == null ? null
                : capacities.findById(id).filter(Capacity::isActive).map(Capacity::getId).orElse(null);
    }

    private static String reportedDigits(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Normalizer.mobile(raw, "reported_mobile");
        } catch (RuntimeException notAMobile) {
            String digits = raw.replaceAll("[^0-9]", "");
            return digits.isEmpty() || digits.length() > 16 ? null : digits;
        }
    }

    /**
     * Out-of-range wheel counts are dropped, not rejected — {@code ck_intake_reported_wheels}
     * would otherwise turn a client bug into a lost photo at INSERT time.
     */
    private static Short wheelsInRange(Short wheels) {
        return wheels == null || wheels < 2 || wheels > 32 ? null : wheels;
    }

    /** Only extensions we can plausibly decode; anything else is stored as .jpg and tried. */
    private static String extensionOf(String filename) {
        if (filename == null) {
            return ".jpg";
        }
        String lower = filename.toLowerCase();
        for (String ext : List.of(".jpg", ".jpeg", ".png", ".webp", ".bmp")) {
            if (lower.endsWith(ext)) {
                return ext;
            }
        }
        return ".jpg";
    }

    public byte[] photo(long intakeId, int index) {
        return photo(intakeId, index, 0);
    }

    /**
     * One photo, optionally shrunk to fit {@code maxWidth} pixels.
     *
     * <p>{@code maxWidth <= 0} means the original, untouched — the viewer wants every pixel,
     * because a plate painted on the side of a truck photographed from across a road is exactly
     * the detail a resize destroys. The worklist wants the opposite; see {@link Thumbnails} for
     * what the list was costing before it could ask.
     *
     * <p>A request that cannot be resized falls back to the original rather than failing. That
     * is a deliberate asymmetry with the rest of this service: everywhere else a thing that
     * cannot be done is an error, but here the caller asked for a cheaper version of something
     * it is entitled to, and the expensive version is still a correct answer.
     */
    public byte[] photo(long intakeId, int index, int maxWidth) {
        VehicleIntake intake = get(intakeId);
        List<String> keys = intake.getImageKeys();
        if (index < 0 || index >= keys.size()) {
            throw new ApiException.NotFound("No photo " + index + " on intake " + intakeId + ".");
        }
        byte[] original = images.get(keys.get(index));
        if (maxWidth <= 0) {
            return original;
        }
        byte[] scaled = Thumbnails.scaleToWidth(original, maxWidth);
        return scaled == null ? original : scaled;
    }

    /**
     * What is already on file under this company name and these numbers.
     *
     * <p><b>Uses the very lookups {@link #complete} uses</b> — {@code findByNameKey} on the
     * lower-cased name, {@code findByMobile} on the digits — rather than a search that merely
     * resembles them. A preview that answers a slightly different question than the write is
     * worse than no preview: it tells a CSR "new company" and then quietly attaches the truck to
     * an existing one, or the reverse.
     *
     * <p>That exactness is also the point. Company matching is <b>exact on the lower-cased
     * name</b>, so "Guru Nanak Road Carrier" and "Guru Nanak Roadcarrier" are two companies.
     * There is no fuzzy match and this endpoint does not invent one; what it can do is show the
     * CSR what exists so they notice before creating the second.
     */
    @Transactional(readOnly = true)
    public Lookup lookup(String companyName, List<String> mobiles) {
        Company company = null;
        String clean = Normalizer.clean(companyName);
        if (clean != null) {
            company = companies.findByNameKey(clean.toLowerCase()).orElse(null);
        }

        List<KnownPerson> people = new ArrayList<>();
        List<String> typed = new ArrayList<>();
        for (String raw : mobiles == null ? List.<String>of() : mobiles) {
            String digits = raw == null ? "" : raw.replaceAll("[^0-9]", "");
            if (digits.length() != 10) {
                continue;
            }
            typed.add(digits);
            users.findByMobile(digits).ifPresent(u -> people.add(new KnownPerson(
                    digits, u.getId(), u.getName(), u.getUserType().name(), u.isActive())));
        }
        List<KnownTransporter> marked = typed.isEmpty() ? List.of()
                : transporters.findActiveByNumbers(typed).stream()
                        .map(m -> new KnownTransporter(m.getMobile(), m.getTransporterId(),
                                m.getName(), m.getFirmName()))
                        .toList();
        return new Lookup(company == null ? null
                : new KnownCompany(company.getId(), company.getName(), company.getMobile()),
                people, marked);
    }

    /**
     * The vehicles already carrying each waiting row's numbers, keyed by intake id. A row that
     * has left the queue is skipped: a completed one's numbers are on the vehicle it became.
     *
     * <p>Every number the worklist shows is looked up -- the resolved ones, the company's and the
     * one the uploader typed -- in one query for the whole page. Advisory: nothing is refused on
     * the strength of it.
     */
    @Transactional(readOnly = true)
    public Map<Long, List<VehicleRepository.NumberMatch>> onVehicles(
            Collection<VehicleIntake> rows) {
        Map<Long, List<String>> numbers = new LinkedHashMap<>();
        for (VehicleIntake row : rows) {
            if (row.getReviewStatus() != ReviewStatus.PENDING) {
                continue;
            }
            List<String> own = numbersOf(row);
            if (!own.isEmpty()) {
                numbers.put(row.getId(), own);
            }
        }
        if (numbers.isEmpty()) {
            return Map.of();
        }
        Map<String, List<VehicleRepository.NumberMatch>> found = vehicles
                .findByNumbers(numbers.values().stream().flatMap(List::stream).distinct().toList())
                .stream()
                .collect(Collectors.groupingBy(VehicleRepository.NumberMatch::getMobile));
        Map<Long, List<VehicleRepository.NumberMatch>> byRow = new LinkedHashMap<>();
        numbers.forEach((id, own) -> byRow.put(id, own.stream()
                .flatMap(m -> found.getOrDefault(m, List.of()).stream())
                .toList()));
        return byRow;
    }

    /**
     * Every number the worklist shows for this row, as 10 digits: the resolved ones, the
     * company's, and the one the uploader typed. A value that is not a 10-digit number is
     * left out rather than guessed at.
     */
    private static List<String> numbersOf(VehicleIntake row) {
        return Stream.concat(row.mobiles().stream(),
                        Stream.of(row.companyMobile(), row.getReportedMobile()))
                .map(IntakeService::tidyMobile)
                .filter(m -> m.length() == 10)
                .distinct()
                .toList();
    }

    /**
     * The transporters each row's numbers belong to, keyed by intake id. Every row passed in is
     * looked at, waiting or done: a transporter's number is still theirs once the entry became
     * a vehicle. Retired transporters are not matched.
     *
     * <p>One query for the whole page, as {@link #onVehicles}. Advisory, like it.
     */
    @Transactional(readOnly = true)
    public Map<Long, List<TransporterRepository.NumberMatch>> transportersFor(
            Collection<VehicleIntake> rows) {
        Map<Long, List<String>> numbers = new LinkedHashMap<>();
        for (VehicleIntake row : rows) {
            List<String> own = numbersOf(row);
            if (!own.isEmpty()) {
                numbers.put(row.getId(), own);
            }
        }
        if (numbers.isEmpty()) {
            return Map.of();
        }
        Map<String, List<TransporterRepository.NumberMatch>> found = transporters
                .findActiveByNumbers(
                        numbers.values().stream().flatMap(List::stream).distinct().toList())
                .stream()
                .collect(Collectors.groupingBy(TransporterRepository.NumberMatch::getMobile));
        Map<Long, List<TransporterRepository.NumberMatch>> byRow = new LinkedHashMap<>();
        numbers.forEach((id, own) -> byRow.put(id, own.stream()
                .flatMap(m -> found.getOrDefault(m, List.of()).stream())
                .toList()));
        return byRow;
    }

    public record KnownCompany(Long id, String name, String mobile) {
    }

    public record KnownPerson(String mobile, Long id, String name, String type, boolean active) {
    }

    public record KnownTransporter(String mobile, Long id, String name, String firmName) {
    }

    public record Lookup(KnownCompany company, List<KnownPerson> people,
                         List<KnownTransporter> transporters) {
    }

    // ── the CSR's end ───────────────────────────────────────────────────────────

    /**
     * Correct what the photo says, without touching what the machine read.
     *
     * <p>Editable from the worklist itself rather than only inside the completion form, because
     * a CSR working a page of twenty spots a wrong plate while scanning and should be able to fix
     * it there — and because a correction made now survives a refresh, where one typed into a
     * form they then close does not.
     *
     * <p>Values are normalised but <b>not rejected</b>, the same rule the OCR columns follow: a
     * half-typed plate mid-correction is not an error, it is someone still typing. The hard
     * validation happens at {@link #complete}, where a vehicle is actually created.
     */
    /**
     * The physical bounds of ck_intake_edited_* (024), checked here so a bad value gets a message
     * on its field instead of a constraint error. 0 is "cleared" and always passes. The
     * wheels-per-axle ratio is left to completion, like every other cross-field rule.
     */
    private static void checkDimensions(Short axles, Short wheels, BigDecimal lengthFt) {
        if (axles != null && axles != 0 && (axles < 1 || axles > 12)) {
            throw new FieldValidationException("no_of_axles", "Axles should be between 1 and 12.");
        }
        if (wheels != null && wheels != 0 && (wheels < 2 || wheels > 32 || wheels % 2 != 0)) {
            throw new FieldValidationException("no_of_wheels",
                    "Wheels should be an even number between 2 and 32.");
        }
        if (lengthFt != null && lengthFt.signum() != 0
                && (lengthFt.compareTo(BigDecimal.valueOf(4)) < 0
                    || lengthFt.compareTo(BigDecimal.valueOf(80)) > 0)) {
            throw new FieldValidationException("length_ft", "Length should be between 4 and 80 ft.");
        }
    }

    @Transactional
    public VehicleIntake correct(long id, String actor, String plate, List<String> mobiles,
                                 String company, String driverName, Long bodyTypeId,
                                 Long capacityId, List<Map<String, Object>> places,
                                 String companyMobile, Short axles, Short wheels,
                                 BigDecimal lengthFt, Boolean verified, Boolean callPending,
                                 String notes) {
        VehicleIntake intake = get(id);
        if (intake.getReviewStatus() != ReviewStatus.PENDING) {
            throw new ApiException.Conflict("This intake was already "
                    + intake.getReviewStatus().name().toLowerCase() + "; it cannot be edited.");
        }

        // A correction is a person's explicit choice, so an unknown id is an error here (0 clears).
        if (bodyTypeId != null && bodyTypeId != 0 && !bodyTypes.existsById(bodyTypeId)) {
            throw new FieldValidationException("body_type_id", "No such body type.");
        }
        if (capacityId != null && capacityId != 0 && !capacities.existsById(capacityId)) {
            throw new FieldValidationException("capacity_id", "No such capacity.");
        }

        List<String> cleanMobiles = null;
        if (mobiles != null) {
            cleanMobiles = mobiles.stream()
                    .map(IntakeService::tidyMobile)
                    .filter(m -> !m.isEmpty())
                    .distinct()
                    .toList();
        }
        checkDimensions(axles, wheels, lengthFt);
        intake.applyCorrection(corrected(plate, true), cleanMobiles, corrected(company, false),
                corrected(driverName, false), bodyTypeId, capacityId, places,
                correctedMobile(companyMobile), actor);
        intake.applyDimensions(axles, wheels, lengthFt);
        if (verified != null) {
            intake.setVerified(verified);
        }
        if (callPending != null) {
            intake.setCallPending(callPending);
        }
        // A remark is ADDED to the log, dated; it never replaces an earlier one.
        addNote(id, notes, actor);
        log.info("intake {} corrected by {}", id, actor);
        return intakes.saveAndFlush(intake);
    }

    /**
     * Tidy one corrected value, preserving the three-way distinction the caller depends on.
     *
     * <p>{@code null} in means the field was not part of this request and must be left alone.
     * Anything blank means the CSR deliberately emptied the box, and comes back as {@code ""} —
     * which is stored, and is how "the machine read a plate but there isn't one" is recorded.
     * Collapsing those two into null would make clearing a bad read impossible.
     */
    /** Digits only; null stays null (not mentioned), blank becomes "" (cleared). */
    private static String correctedMobile(String value) {
        if (value == null) {
            return null;
        }
        String digits = tidyMobile(value);
        if (digits.length() > 16) {
            throw new FieldValidationException("company_mobile", "That is too long for a phone number.");
        }
        return digits;
    }

    /**
     * A number typed on the worklist, as digits. A +91 or leading-0 prefix is taken off, so
     * "+91 98765 43210" is stored as 9876543210 exactly as it would have been at upload.
     * Deliberately lenient otherwise: a half-heard number is kept as typed rather than refused,
     * and is validated when the vehicle is created. Blank gives "".
     */
    static String tidyMobile(String raw) {
        String digits = raw == null ? "" : raw.replaceAll("[^0-9]", "");
        if (digits.length() == 12 && digits.startsWith("91")) {
            return digits.substring(2);
        }
        if (digits.length() == 11 && digits.startsWith("0")) {
            return digits.substring(1);
        }
        return digits;
    }

    private static String corrected(String value, boolean upperCase) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return upperCase ? trimmed.toUpperCase() : trimmed;
    }

    /**
     * Turn a reviewed intake into a real vehicle.
     *
     * <p>Delegates wholly to {@link VehicleService#intake}, so the vehicle is created by the
     * same code that serves the manual form — including the rule that a company's truck may only
     * be driven by someone on its books, and that preferred locations land on the company when
     * one owns the truck.
     *
     * <p>Deliberately <b>does not</b> require {@link ProcessingStatus#DONE}. A CSR who can read
     * the plate off a photo the machine gave up on should not have to do anything else first
     * — and since nothing will retry it automatically, waiting would mean waiting forever.
     */
    @Transactional
    public VehicleIntake complete(long id, String actor, String registrationNumber,
                                  Long bodyTypeId, VehicleService.Contacts contacts,
                                  Short axles, Short wheels, String capacity,
                                  BigDecimal lengthFt, List<VehicleService.CityRef> places,
                                  Boolean verified, String notes) {
        VehicleIntake intake = get(id);
        requireUnreviewed(intake, "complete");

        // Optional: a vehicle may be created before anyone has the plate (changeset 023).
        String canonical = Normalizer.optionalRegistration(registrationNumber,
                "registration_number");
        if (canonical != null) {
            vehicles.findByRegistrationNumber(canonical).ifPresent(existing -> {
                // A plain 409 from uq_vehicles_reg would be true but unhelpful. The CSR needs to
                // know the truck is already on file so they can open it rather than retype it.
                throw new ApiException.Conflict(
                        "Vehicle " + canonical + " is already registered (id " + existing.getId()
                        + "). Discard this photo, or open the existing vehicle.");
            });
        }

        // A remark typed on the completion form joins the log first; the vehicle then carries the
        // whole log as dated lines.
        addNote(id, notes, actor);
        Vehicle vehicle = vehicleService.intake(canonical, bodyTypeId, contacts,
                axles, wheels, capacity, lengthFt, places == null ? List.of() : places,
                vehicleNotesFrom(notesOf(id), java.time.ZoneId.systemDefault()),
                // The desk often lacks the capacity on the first call.
                false);
        // The form's tick wins; without one, whatever was saved on the row while working it.
        if (verified != null) {
            intake.setVerified(verified);
        }
        if (intake.isVerified()) {
            vehicle.setVerified(true);
            vehicles.saveAndFlush(vehicle);
        }
        intake.complete(vehicle.getId(), actor);
        log.info("intake {} COMPLETED as vehicle {} by {}", id, vehicle.getId(), actor);
        return intakes.saveAndFlush(intake);
    }

    /**
     * Take an intake off the worklist. <b>A soft delete</b>: the row is marked DISCARDED and
     * kept, with its photos, its remarks, who removed it and why.
     *
     * <p>It leaves every worklist tab, and stays in the administrator's "entries by user" report,
     * so deleting an entry cannot lower the count of what a person sent in.
     *
     * <p>Only an unreviewed row: a COMPLETED one is the provenance of a vehicle, and stays as it
     * is.
     */
    @Transactional
    public void discard(long id, String actor, String reason) {
        VehicleIntake intake = get(id);
        requireUnreviewed(intake, "discard");
        String why = Normalizer.clean(reason);
        intake.discard(actor, why);
        intakes.saveAndFlush(intake);
        log.info("intake {} DISCARDED by {}{}", id, actor, why == null ? "" : ": " + why);
    }

    /**
     * Put a row back in the OCR queue.
     *
     * <p><b>The only way a failed photo is ever read again.</b> The worker retries nothing on
     * its own: one failed attempt marks the row FAILED and no poll will pick it up. FreightDesk
     * cannot even do this much — its FAILED is terminal and not re-run by a restart either.
     *
     * <p>The only place this service writes the machine dimension. {@code attempts} is not
     * reset: it counts how many times a human has asked.
     */
    @Transactional
    public VehicleIntake retry(long id) {
        VehicleIntake intake = get(id);
        if (intake.getReviewStatus() != ReviewStatus.PENDING) {
            throw new ApiException.Conflict("This intake was already "
                    + intake.getReviewStatus().name().toLowerCase() + " and cannot be re-read.");
        }
        if (intake.getProcessingStatus() == ProcessingStatus.PROCESSING) {
            throw new ApiException.Conflict(
                    "A worker is reading this one now. Wait for it to finish or fail.");
        }
        if (intakes.requeue(id) == 0) {
            // The row changed between the checks above and the UPDATE -- a worker claimed it,
            // or someone completed it. The re-read gives the caller the current reason.
            VehicleIntake now = get(id);
            throw new ApiException.Conflict(now.getProcessingStatus() == ProcessingStatus.PROCESSING
                    ? "A worker is reading this one now. Wait for it to finish or fail."
                    : "This intake changed while you were looking at it. Reload and try again.");
        }
        log.info("intake {} re-queued for OCR", id);
        return get(id);
    }

    private static void requireUnreviewed(VehicleIntake intake, String verb) {
        if (intake.getReviewStatus() == ReviewStatus.COMPLETED) {
            throw new ApiException.Conflict(
                    "This intake was already completed as vehicle " + intake.getVehicleId() + ".");
        }
        if (intake.getReviewStatus() == ReviewStatus.DISCARDED) {
            throw new ApiException.Conflict("This intake was deleted; it cannot be "
                    + (verb.endsWith("e") ? verb + "d." : verb + "ed."));
        }
    }
}
