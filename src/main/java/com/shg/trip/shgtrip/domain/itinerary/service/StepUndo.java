package com.shg.trip.shgtrip.domain.itinerary.service;

import com.shg.trip.shgtrip.domain.itinerary.entity.Itinerary;
import com.shg.trip.shgtrip.global.exception.BusinessException;
import com.shg.trip.shgtrip.global.exception.ErrorCode;
import jakarta.persistence.EntityManager;

/**
 * One private snapshot on the itinerary row. Call only under the existing owner-checked edit lock.
 * PostgreSQL restores original identities, including removed steps, without consuming sequences.
 * The snapshot never comes from an HTTP body or the analytics event stream.
 */
final class StepUndo {
    private StepUndo() {}

    static String capture(EntityManager em, long id) {
        return (String) em.createNativeQuery("""
                SELECT CAST(jsonb_build_object(
                  'cost', i.estimated_cost, 'notices', i.quality_notices,
                  'steps', (SELECT jsonb_agg(s ORDER BY s.id) FROM itinerary_steps s WHERE s.itinerary_id=i.id),
                  'options', (SELECT jsonb_agg(a ORDER BY a.id) FROM alternative_options a
                              JOIN itinerary_steps s ON s.id=a.step_id WHERE s.itinerary_id=i.id)
                ) AS text) FROM itineraries i WHERE i.id=:id
                """).setParameter("id", id).getSingleResult();
    }

    static void remember(EntityManager em, Itinerary trip, String snapshot) {
        int rows = em.createNativeQuery("""
                UPDATE itineraries SET last_step_edit = CAST(:snapshot AS jsonb) ||
                    jsonb_build_object('revision', version, 'owner', user_id, 'story', story_status)
                WHERE id=:id AND version=:version
                """).setParameter("id", trip.getId()).setParameter("version", trip.getVersion())
                .setParameter("snapshot", snapshot).executeUpdate();
        if (rows != 1) throw conflict();
    }

    static void restore(EntityManager em, Itinerary trip) {
        long id = trip.getId();
        // Story completion uses a bulk update without changing @Version. Do not replace it with stale text.
        var snapshots = em.createNativeQuery("""
                SELECT CAST(last_step_edit AS text) FROM itineraries
                WHERE id=:id AND CAST(last_step_edit->>'owner' AS bigint)=user_id
                  AND CAST(last_step_edit->>'revision' AS integer)=version
                  AND (last_step_edit->>'story') IS NOT DISTINCT FROM story_status
                """).setParameter("id", id).getResultList();
        if (snapshots.size() != 1) throw conflict();
        Object before = snapshots.getFirst();
        em.createNativeQuery("""
                DELETE FROM alternative_options WHERE step_id IN
                (SELECT id FROM itinerary_steps WHERE itinerary_id=:id)
                """).setParameter("id",id).executeUpdate();
        em.createNativeQuery("DELETE FROM itinerary_steps WHERE itinerary_id=:id")
                .setParameter("id", id).executeUpdate();
        em.createNativeQuery("""
                INSERT INTO itinerary_steps SELECT s.* FROM jsonb_populate_recordset(
                   CAST(NULL AS itinerary_steps), NULLIF(CAST(:snapshot AS jsonb)->'steps', CAST('null' AS jsonb))) AS s
                WHERE s.itinerary_id=:id
                """)
                .setParameter("snapshot",before).setParameter("id",id).executeUpdate();
        em.createNativeQuery("""
                INSERT INTO alternative_options SELECT a.* FROM jsonb_populate_recordset(
                   CAST(NULL AS alternative_options), NULLIF(CAST(:snapshot AS jsonb)->'options', CAST('null' AS jsonb))) AS a
                JOIN itinerary_steps s ON s.id=a.step_id WHERE s.itinerary_id=:id
                """).setParameter("snapshot",before).setParameter("id",id).executeUpdate();
        em.createNativeQuery("""
                UPDATE itineraries SET last_step_edit=NULL,
                  estimated_cost=CAST(last_step_edit->>'cost' AS numeric),
                  quality_notices=CASE WHEN jsonb_typeof(last_step_edit->'notices')='array'
                      THEN ARRAY(SELECT jsonb_array_elements_text(last_step_edit->'notices')) END
                WHERE id=:id
                """).setParameter("id",id).executeUpdate();
        em.clear();
    }

    static BusinessException conflict() {
        return new BusinessException(ErrorCode.ITINERARY_VERSION_CONFLICT);
    }
}
