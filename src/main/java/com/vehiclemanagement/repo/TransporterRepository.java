package com.vehiclemanagement.repo;

import com.vehiclemanagement.domain.Transporter;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface TransporterRepository extends JpaRepository<Transporter, Long> {

    /** Casts before every null test -- see UserRepository.search for why they are not optional. */
    @Query(value = """
            SELECT t.* FROM transporters t
             WHERE (CAST(:q AS TEXT) IS NULL
                    OR t.name ILIKE CAST(:q AS TEXT) OR t.firm_name ILIKE CAST(:q AS TEXT)
                    OR EXISTS (SELECT 1 FROM transporter_numbers n
                                WHERE n.transporter_id = t.id AND n.mobile ILIKE CAST(:q AS TEXT)))
               AND (CAST(:active AS BOOLEAN) IS NULL OR t.is_active = CAST(:active AS BOOLEAN))
            """,
            countQuery = """
            SELECT count(*) FROM transporters t
             WHERE (CAST(:q AS TEXT) IS NULL
                    OR t.name ILIKE CAST(:q AS TEXT) OR t.firm_name ILIKE CAST(:q AS TEXT)
                    OR EXISTS (SELECT 1 FROM transporter_numbers n
                                WHERE n.transporter_id = t.id AND n.mobile ILIKE CAST(:q AS TEXT)))
               AND (CAST(:active AS BOOLEAN) IS NULL OR t.is_active = CAST(:active AS BOOLEAN))
            """,
            nativeQuery = true)
    Page<Transporter> search(@Param("q") String q, @Param("active") Boolean active, Pageable page);

    /**
     * Whoever else holds this number, in any position. Retired rows count: a number must not be
     * given to a second person just because the first is not in use.
     */
    @Query(value = """
            SELECT t.* FROM transporters t
              JOIN transporter_numbers n ON n.transporter_id = t.id
             WHERE n.mobile = :number AND t.id <> :exceptId
             LIMIT 1
            """, nativeQuery = true)
    Optional<Transporter> findOtherHolding(@Param("number") String number,
                                           @Param("exceptId") long exceptId);

    /** The active transporters holding any of these numbers, one row per number matched. */
    @Query(value = """
            SELECT n.mobile AS mobile, t.id AS transporterId, t.name AS name,
                   t.firm_name AS firmName
              FROM transporter_numbers n
              JOIN transporters t ON t.id = n.transporter_id
             WHERE t.is_active AND n.mobile IN (:numbers)
             ORDER BY n.mobile, t.id
            """, nativeQuery = true)
    List<NumberMatch> findActiveByNumbers(@Param("numbers") Collection<String> numbers);

    /** Every number of these transporters, in the order each was listed. */
    @Query(value = """
            SELECT n.transporter_id AS transporterId, n.mobile AS mobile
              FROM transporter_numbers n
             WHERE n.transporter_id IN (:ids)
             ORDER BY n.transporter_id, n.position
            """, nativeQuery = true)
    List<Held> numbersOf(@Param("ids") Collection<Long> ids);

    /**
     * The numbers are replaced by deleting and re-inserting, in that order and straight away:
     * going through the entity would let Hibernate insert before it deletes, and a number that
     * only moved from one position to another would meet its own old row.
     */
    @Modifying(flushAutomatically = true)
    @Query(value = "DELETE FROM transporter_numbers WHERE transporter_id = :id", nativeQuery = true)
    void deleteNumbers(@Param("id") long id);

    @Modifying
    @Query(value = """
            INSERT INTO transporter_numbers (transporter_id, position, mobile)
            VALUES (:id, :position, :mobile)
            """, nativeQuery = true)
    void insertNumber(@Param("id") long id, @Param("position") int position,
                      @Param("mobile") String mobile);

    /** Projection for {@link #findActiveByNumbers}. */
    interface NumberMatch {
        /** The number that matched. */
        String getMobile();

        Long getTransporterId();

        String getName();

        String getFirmName();
    }

    /** Projection for {@link #numbersOf}. */
    interface Held {
        Long getTransporterId();

        String getMobile();
    }
}
