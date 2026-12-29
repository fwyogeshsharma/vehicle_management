package com.vehiclemanagement.domain;

import jakarta.persistence.*;

import java.time.OffsetDateTime;

/**
 * A transport contact the desk already knows, recognised by their number when it reaches Intake.
 *
 * <p>Not a {@link Company} (which owns vehicles) and not a {@link User} (who drives or owns
 * them): a transporter owns nothing here and drives nothing, and nothing points at this row.
 * Keeping it apart is what stops the ownership and employment rules having to ask what kind of
 * row they are holding.
 */
@Entity
@Table(name = "transporters")
public class Transporter {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 120)
    private String name;

    /** The firm they trade as, when that is not their own name. */
    @Column(name = "firm_name", length = 160)
    private String firmName;

    @Column(length = 300)
    private String address;

    @Column(length = 2000)
    private String notes;

    /** Retired, never deleted. A retired transporter's numbers are no longer matched. */
    @Column(name = "is_active", nullable = false)
    private boolean active = true;

    @Column(name = "recorded_by", length = 128)
    private String recordedBy;

    @Column(name = "created_at", insertable = false, updatable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", insertable = false, updatable = false)
    private OffsetDateTime updatedAt;

    protected Transporter() {
    }

    /** Its numbers (up to four) are rows of {@code transporter_numbers}, kept by the service. */
    public Transporter(String name) {
        this.name = name;
    }

    public Long getId() { return id; }
    public String getName() { return name; }
    public void setName(String v) { this.name = v; }
    public String getFirmName() { return firmName; }
    public void setFirmName(String v) { this.firmName = v; }
    public String getAddress() { return address; }
    public void setAddress(String v) { this.address = v; }
    public String getNotes() { return notes; }
    public void setNotes(String v) { this.notes = v; }
    public boolean isActive() { return active; }
    public void setActive(boolean v) { this.active = v; }
    public String getRecordedBy() { return recordedBy; }
    public void setRecordedBy(String v) { this.recordedBy = v; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public OffsetDateTime getUpdatedAt() { return updatedAt; }
}
