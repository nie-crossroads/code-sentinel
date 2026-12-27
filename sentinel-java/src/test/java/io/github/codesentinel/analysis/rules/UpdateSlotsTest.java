package io.github.codesentinel.analysis.rules;

import io.github.codesentinel.analysis.rules.UpdateSlots.Slot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class UpdateSlotsTest {
    private static final String SIMPLE = "update parcels set route_code=? where parcel_id=?";

    @Test
    void preservesPlaceholderOrderAndOriginalColumnSpelling() {
        var result = UpdateSlots.parse("""
                UpDaTe logistics . parcels
                   SeT route_code = ?, `Counter2` = ?, "LastScan"=?
                 wHeRe PARCELS.parcel_id = ? aND logistics.parcels.site = ?;
                """);
        assertEquals(List.of(new Slot("SET", "route_code"), new Slot("SET", "Counter2"),
                new Slot("SET", "LastScan"), new Slot("WHERE", "parcel_id"), new Slot("WHERE", "site")), result);
        assertThrows(UnsupportedOperationException.class, result::clear);
    }

    @Test
    void keepsSeparateAssignmentsAndPredicatesOnTheSameColumn() {
        assertEquals(List.of(new Slot("SET", "版本"), new Slot("WHERE", "版本")),
                UpdateSlots.parse("UPDATE \"Catalog\".\"Item\" SET 版本=? WHERE \"Item\".版本=?"));
    }

    @Test
    void ignoresOnlyCompleteOrdinaryCommentsAndKeepsTokenBoundaries() {
        var sql = "/* WHERE x = ? */UPDATE/**/parcels -- ignored SET ?\r\n"
                + "SET route_code/*, extra = ? */= ?\t -- ?\n"
                + "WHERE parcel_id=/* ?; */?;-- done ?";
        assertEquals(List.of(new Slot("SET", "route_code"), new Slot("WHERE", "parcel_id")), UpdateSlots.parse(sql));
        assertTrue(UpdateSlots.parse(SIMPLE.replace("update", "up/**/date")).isEmpty());
        assertTrue(UpdateSlots.parse(SIMPLE.replace("route_code", "route/**/_code")).isEmpty());
    }

    @Test
    void boundsTheEntireStatementAndCountsOnlyActualParameters() {
        String assignments = IntStream.rangeClosed(1, 15).mapToObj(i -> "c" + i + "=?")
                .collect(Collectors.joining(","));
        String sql = "UPDATE t SET " + assignments + " WHERE pk=? /* ? */";
        var slots = UpdateSlots.parse(sql);
        assertEquals(16, slots.size());
        assertEquals(new Slot("SET", "c15"), slots.get(14));
        assertEquals(new Slot("WHERE", "pk"), slots.getLast());
        assertTrue(UpdateSlots.parse(sql + " AND branch=?").isEmpty());
        assertTrue(UpdateSlots.parse(SIMPLE + " ".repeat(4096)).isEmpty());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "  ", "select * from t where id=?", "delete from t where id=?", "update t set x=?",
            "update t set where k=?", "update t set x=?, where id=?", "update t set x=? where",
            "update t set x=? where id=? and", "update t set x=? where id=? or k=?",
            "update t set x=? where id=? and (v=?)", "update t set x=? where id in (?,?)",
            "update t set x=x+? where id=?", "update t set x=coalesce(?,0) where id=?",
            "update t set x=0 where id=?", "update t set x=?::int where id=?",
            "update t set x=:value where id=?", "update t set x=? where id=?1",
            "update t set x=? where id=#{id}", "update ${table} set x=? where k=?",
            "update t set x='?' where id=?", "update t set x=? where id=\"?\"",
            "update t set \"x?\"=? where id=?", "update t set `x?`=? where k=?",
            "update t set x=? where k=?; delete from t", "update t set x=? where k=?;;",
            "update t set x=? where k=? returning id", "update t set x=?,X=? where k=?",
            "update t alias set x=? where k=?", "update t set x=? where another.k=?",
            "update s.t set other.t.x=? where k=?", "update \"MyTable\" set x=? where \"mytable\".k=?",
            "update t set x=? where k=? /* unterminated", "update t set x=? /* outer /* inner */ where k=?",
            "update t set x=? /* /*/ where k=?",
            "update t set x=? /*! , y=? */ where k=?", "update t set x=? /*M! , y=? */ where k=?",
            "update /*+ hint */ t set x=? where k=?", "update t set x=? where k=?\0",
            "update t set x=? -- where k=?", "update t set x=? where k=?--1"
    })
    void rejectsUnsupportedStatementsWithoutReturningPartialBindings(String sql) {
        assertEquals(List.of(), UpdateSlots.parse(sql));
    }
}
