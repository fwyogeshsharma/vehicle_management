package com.vehiclemanagement.web.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Size;
import com.vehiclemanagement.domain.ProcessingStatus;
import com.vehiclemanagement.domain.ReviewStatus;
import com.vehiclemanagement.domain.VehicleIntake;
import com.vehiclemanagement.repo.TransporterRepository;
import com.vehiclemanagement.repo.VehicleRepository;
import jakarta.validation.constraints.NotBlank;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * Everything the photo-intake endpoints send and receive.
 *
 * <p>There are no worker DTOs here any more. The OCR worker polls {@code vehicle_intake}
 * directly over PostgreSQL and writes its results the same way, so the claim/report shapes that
 * used to live in this file are now column names in
 * {@code vehicleManagementOcr/ocr/db.py} instead.
 */
public final class IntakeDtos {

    private IntakeDtos() {
    }

    /**
     * A row in the CSR's worklist.
     *
     * <p>The {@code reported*} and {@code ocr*} fields are kept apart on purpose. Merging them
     * into one "best guess" would destroy the only thing that makes a wrong value explainable:
     * knowing whether a human typed it or a machine read it.
     *
     * <p>Both status columns are exposed, and the UI needs both: "OCR failed" and "nobody has
     * rung them" are different facts, and a row can be the first without being blocked on it.
     */
    public record Summary(Long id,
                          ProcessingStatus processingStatus, ReviewStatus reviewStatus,
                          int photoCount,
                          String reportedPlate, String reportedMobile, String reportedCompany,
                          String reportedBy,
                          /** users.id of the uploading account; null before changeset 025. */
                          Long uploadedBy,
                          /** That account's current name, for display. */
                          String uploadedByName,
                          String reportedDriverName,
                          String reportedCompanyMobile,
                          String location,
                          String ocrPlate, List<String> ocrMobiles, String ocrCompany,
                          String ocrConfidence,
                          /**
                           * What the CSR says it is, and what everything downstream should use.
                           * Null where nobody has corrected that field — which is not the same
                           * as a CSR deliberately clearing a bad read.
                           */
                          String editedPlate, List<String> editedMobiles, String editedCompany,
                          String editedDriverName, String editedCompanyMobile,
                          List<Map<String, Object>> editedPlaces,
                          String editedBy,
                          /** The above resolved against the OCR reads. What to display. */
                          String plate, List<String> mobiles, String company, String driverName,
                          String companyMobile,
                          /** Single columns: the app's value at upload, then the CSR's. */
                          Long bodyTypeId, Long capacityId,
                          /** The CSR's, or for wheels the app's when uncorrected. Null if unknown. */
                          Short noOfAxles, Short noOfWheels, BigDecimal lengthFt,
                          /** The CSR has confirmed the details; copied to the vehicle on completion. */
                          boolean verified,
                          /** The CSR still has to ring the driver. */
                          boolean callPending,
                          /** The CSR's remarks, oldest first. Each is dated and never edited. */
                          List<Note> noteLog,
                          short attempts, String processingError,
                          Long vehicleId, String reviewedBy, String reviewNote,
                          OffsetDateTime capturedAt, OffsetDateTime createdAt,
                          OffsetDateTime processedAt,
                          /**
                           * Vehicles already carrying one of these numbers. Filled on the
                           * worklist, one row's detail and a save, for a row still waiting;
                           * empty everywhere else.
                           */
                          List<OnVehicle> onVehicles,
                          /**
                           * The transporters (active ones) who hold one of these numbers. Filled
                           * wherever {@code onVehicles} is, for a row in any state.
                           */
                          List<TransporterMark> transporters) {

        public static Summary from(VehicleIntake i) {
            return from(i, null);
        }

        public static Summary from(VehicleIntake i, String uploadedByName) {
            return from(i, uploadedByName, List.of());
        }

        public static Summary from(VehicleIntake i, String uploadedByName,
                                   List<com.vehiclemanagement.domain.IntakeNote> notes) {
            return from(i, uploadedByName, notes, List.of());
        }

        public static Summary from(VehicleIntake i, String uploadedByName,
                                   List<com.vehiclemanagement.domain.IntakeNote> notes,
                                   List<VehicleRepository.NumberMatch> onVehicles) {
            return from(i, uploadedByName, notes, onVehicles, List.of());
        }

        public static Summary from(VehicleIntake i, String uploadedByName,
                                   List<com.vehiclemanagement.domain.IntakeNote> notes,
                                   List<VehicleRepository.NumberMatch> onVehicles,
                                   List<TransporterRepository.NumberMatch> transporters) {
            return new Summary(i.getId(),
                    i.getProcessingStatus(), i.getReviewStatus(), i.getImageKeys().size(),
                    i.getReportedPlate(), i.getReportedMobile(), i.getReportedCompany(),
                    i.getReportedBy(), i.getUploadedBy(), uploadedByName,
                    i.getReportedDriverName(),
                    i.getReportedCompanyMobile(),
                    i.getLocation(),
                    i.getOcrPlate(), i.getOcrMobiles(), i.getOcrCompany(),
                    i.getOcrConfidence(),
                    i.getEditedPlate(), i.getEditedMobiles(), i.getEditedCompany(),
                    i.getEditedDriverName(), i.getEditedCompanyMobile(),
                    i.getEditedPlaces(), i.getEditedBy(),
                    i.plate(), i.mobiles(), i.company(), i.driverName(), i.companyMobile(),
                    i.getBodyTypeId(), i.getCapacityId(),
                    i.noOfAxles(), i.noOfWheels(), i.lengthFt(),
                    i.isVerified(), i.isCallPending(),
                    notes.stream().map(Note::from).toList(),
                    i.getAttempts(), i.getProcessingError(),
                    i.getVehicleId(), i.getReviewedBy(), i.getReviewNote(),
                    i.getCapturedAt(), i.getCreatedAt(), i.getProcessedAt(),
                    onVehicles.stream().map(OnVehicle::from).toList(),
                    transporters.stream().map(TransporterMark::from).toList());
        }
    }

    /** A vehicle that already has one of this row's numbers, and whose number it is there. */
    public record OnVehicle(String mobile, Long vehicleId, String registrationNumber,
                            boolean active, String name,
                            /** DRIVER, OWNER or COMPANY. */
                            String role) {

        public static OnVehicle from(VehicleRepository.NumberMatch m) {
            return new OnVehicle(m.getMobile(), m.getVehicleId(), m.getRegistrationNumber(),
                    m.getActive(), m.getName(), m.getRole());
        }
    }

    /** A transporter the desk knows, who holds one of this row's numbers. */
    public record TransporterMark(String mobile, Long transporterId, String name,
                                  String firmName) {

        public static TransporterMark from(TransporterRepository.NumberMatch m) {
            return new TransporterMark(m.getMobile(), m.getTransporterId(), m.getName(),
                    m.getFirmName());
        }
    }

    /** One dated remark. Read-only: remarks are added, never changed. */
    public record Note(Long id, String text, String createdBy, OffsetDateTime createdAt) {

        public static Note from(com.vehiclemanagement.domain.IntakeNote n) {
            return new Note(n.getId(), n.getBody(), n.getCreatedBy(), n.getCreatedAt());
        }
    }

    /** As {@link Summary}, plus the raw candidates — for when a read looks wrong. */
    public record Detail(Summary summary, Map<String, Object> ocrRaw) {

        public static Detail from(VehicleIntake i) {
            return from(i, null);
        }

        public static Detail from(VehicleIntake i, String uploadedByName) {
            return new Detail(Summary.from(i, uploadedByName), i.getOcrRaw());
        }
    }

    /** What the upload endpoint returns: an id and a status to poll, nothing more. */
    public record Accepted(Long id, ProcessingStatus processingStatus, int photosAccepted,
                           String message) {
    }

    /**
     * Completing an intake: the same fields as the manual intake form.
     *
     * <p>Deliberately the same shape as {@link VehicleDtos.IntakeRequest} — the CSR is filling
     * in the very same form, just with some boxes already populated from the photo.
     */
    public record CompleteRequest(/** Optional: the plate may not be known yet. */
                                  String registrationNumber,
                                  /** Optional: null means "not known yet". */
                                  Long bodyTypeId,
                                  @Size(max = 120) String driverName,
                                  @NotBlank String driverMobile,
                                  /**
                                   * A second way to reach the same driver. A truck's side often
                                   * carries several numbers and OCR now returns all of them;
                                   * this is where the CSR puts the one that is also the
                                   * driver's. Optional, and never used to look anyone up.
                                   */
                                  String driverAltMobile,
                                  @Size(max = 160) String companyName,
                                  /** The transport office's number, stored on the company. */
                                  String companyMobile,
                                  Short noOfAxles,
                                  Short noOfWheels,
                                  /** Free text. Ignored when {@code capacityId} is given. */
                                  @Size(max = 32) String capacity,
                                  /** A pick-list entry; stored on the vehicle as its label. */
                                  Long capacityId,
                                  @DecimalMax("999.99") BigDecimal lengthFt,
                                  List<VehicleDtos.@Valid Place> places,
                                  /** Null falls back to the tick saved on the intake row. */
                                  Boolean verified,
                                  /** Remarks for the vehicle. Null falls back to the row's notes. */
                                  String notes) {
    }

    /**
     * A correction from the worklist.
     *
     * <p>Every field is optional and <b>null means "not mentioned"</b>, leaving that value as it
     * was. An empty string or an empty list is a deliberate clearing. Without that distinction a
     * request that only fixes the company would silently wipe the plate.
     */
    public record CorrectRequest(@Size(max = 32) String plate, List<String> mobiles, @Size(max = 160) String company,
                                 /** The company's own number; "" clears it. Separate from mobiles. */
                                 String companyMobile,
                                 @Size(max = 120) String driverName, Long bodyTypeId, Long capacityId,
                                 /** [{state_id, city_id|null}] — a null city is the whole state. */
                                 List<Map<String, Object>> places,
                                 /** As body_type_id: null leaves it, 0 clears it. */
                                 Short noOfAxles, Short noOfWheels, @DecimalMax("999.99") BigDecimal lengthFt,
                                 /** Null leaves it as it was. */
                                 Boolean verified,
                                 /** Null leaves it as it was. */
                                 Boolean callPending,
                                 /** A NEW remark to add to the log; null or blank adds nothing. */
                                 @Size(max = 1000) String notes) {
    }

    public record DiscardRequest(String reason) {
    }

    /**
     * The tab counts the worklist shows, so a CSR can see what is waiting without clicking.
     *
     * <p>Named for the questions rather than the columns: {@code toCall} is the only one that is
     * a queue, and it is the pair (review PENDING, processing DONE).
     */
    public record Counts(long toCall, long waiting, long failed,
                         long completed, long discarded, long all) {
    }

    /** Someone who has added entries, and how many. */
    public record Uploader(Long userId, String name, long total) {
    }

    /** Entries added on one calendar day. */
    public record Day(java.time.LocalDate date, long count) {
    }

    /** One uploader's entries per day, newest first, with the overall total. */
    public record DailyCounts(long total, List<Day> days) {
    }
}
