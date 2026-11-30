package com.platform.bpm.exposer.query;

import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Maps flat read-model rows ({@code platform.idx_*}) to plain Java values.
 *
 * <p>The worklist queries use {@code SELECT *}, which includes the PostgreSQL {@code TEXT[]} columns
 * {@code active_assignees} / {@code active_candidate_groups}. The driver's array object exposes the
 * complete {@code PGConnection} graph through its getters, which Jackson cannot serialize
 * ("Document nesting depth (501) exceeds the maximum allowed"), so the API answered with a broken
 * body. Arrays are therefore converted into a plain {@code List<String>} before the row reaches the
 * REST layer.
 */
final class WorklistRowMapper implements RowMapper<Map<String, Object>> {

    static final WorklistRowMapper INSTANCE = new WorklistRowMapper();

    private WorklistRowMapper() {
    }

    @Override
    public Map<String, Object> mapRow(ResultSet rs, int rowNum) throws SQLException {
        ResultSetMetaData metaData = rs.getMetaData();
        Map<String, Object> row = new LinkedHashMap<>();
        for (int column = 1; column <= metaData.getColumnCount(); column++) {
            row.put(metaData.getColumnLabel(column), normalize(rs.getObject(column)));
        }
        return row;
    }

    private static Object normalize(Object value) throws SQLException {
        if (value instanceof java.sql.Array sqlArray) {
            try {
                Object raw = sqlArray.getArray();
                if (raw instanceof Object[] elements) {
                    return Arrays.asList(elements);
                }
                return raw;
            } finally {
                sqlArray.free();
            }
        }
        return value;
    }
}
