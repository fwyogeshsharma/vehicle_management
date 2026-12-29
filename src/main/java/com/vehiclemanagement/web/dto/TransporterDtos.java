package com.vehiclemanagement.web.dto;

import com.vehiclemanagement.domain.Transporter;
import com.vehiclemanagement.service.TransporterService;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;
import java.util.List;

/** Transporters on the wire. */
public final class TransporterDtos {

    private TransporterDtos() {
    }

    /**
     * Only the name and the first number are required; the rest is context for whoever rings.
     *
     * <p>{@code mobiles} takes up to four numbers, in the order to show them. Blank entries are
     * skipped, so a form with four boxes sends all four. The cap on the raw list is only a guard
     * against a runaway request: the real limit, on numbers actually given, is in the service.
     */
    public record SaveRequest(@NotBlank(message = "A transporter needs a name.")
                              @Size(max = 120) String name,
                              @Size(max = 160) String firmName,
                              @NotNull(message = "A transporter needs at least one number.")
                              @Size(max = 12) List<String> mobiles,
                              @Size(max = 300) String address,
                              @Size(max = 2000) String notes) {

        public TransporterService.Request toRequest() {
            return new TransporterService.Request(name, firmName, mobiles, address, notes);
        }
    }

    public record Detail(Long id, String name, String firmName,
                         /** Up to four, in the order they were listed. */
                         List<String> mobiles,
                         String address, String notes, boolean active, String recordedBy,
                         OffsetDateTime createdAt, OffsetDateTime updatedAt) {

        public static Detail from(Transporter t, List<String> mobiles) {
            return new Detail(t.getId(), t.getName(), t.getFirmName(), mobiles, t.getAddress(),
                    t.getNotes(), t.isActive(), t.getRecordedBy(), t.getCreatedAt(),
                    t.getUpdatedAt());
        }
    }
}
