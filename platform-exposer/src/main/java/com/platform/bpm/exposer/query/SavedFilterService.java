package com.platform.bpm.exposer.query;

import com.platform.bpm.core.security.ConditionNode;
import com.platform.bpm.core.security.UserContext;
import com.platform.bpm.exposer.query.SavedFilterModels.SaveFilterRequest;
import com.platform.bpm.exposer.query.SavedFilterModels.SavedFilter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class SavedFilterService {

    private static final Set<String> ALLOWED_SORT_DIRS = Set.of("ASC", "DESC");

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public SavedFilterService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional(readOnly = true)
    public List<SavedFilter> listFilters(String className, UserContext user) {
        String sql = """
                SELECT id, owner_user_id, class_name, filter_name, is_shared_role,
                       filter_ast, sort_by, sort_dir, updated_at
                FROM platform.worklist_saved_filter
                WHERE class_name = ?
                  AND (owner_user_id = ? OR is_shared_role = ANY(?::text[]))
                ORDER BY filter_name ASC
                """;
        String[] roleArray = user.roles() != null ? user.roles().toArray(String[]::new) : new String[0];
        return jdbcTemplate.query(sql, this::mapRow, className, user.userId(), roleArray);
    }

    @Transactional(readOnly = true)
    public SavedFilter getFilterForUser(UUID filterId, UserContext user) {
        String sql = """
                SELECT id, owner_user_id, class_name, filter_name, is_shared_role,
                       filter_ast, sort_by, sort_dir, updated_at
                FROM platform.worklist_saved_filter
                WHERE id = ?
                  AND (owner_user_id = ? OR is_shared_role = ANY(?::text[]))
                """;
        String[] roleArray = user.roles() != null ? user.roles().toArray(String[]::new) : new String[0];
        List<SavedFilter> rows = jdbcTemplate.query(sql, this::mapRow, filterId, user.userId(), roleArray);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("Saved filter not found or not accessible: " + filterId);
        }
        return rows.getFirst();
    }

    @Transactional
    public SavedFilter upsertFilter(SaveFilterRequest req, UserContext user) {
        String sortBy = (req.sortBy() == null || req.sortBy().isBlank()) ? "urgency_score" : req.sortBy().trim();
        String sortDir = (req.sortDir() == null || req.sortDir().isBlank()) ? "DESC" : req.sortDir().trim().toUpperCase();
        if (!ALLOWED_SORT_DIRS.contains(sortDir)) {
            throw new IllegalArgumentException("Unsupported sort direction: " + sortDir);
        }

        String astJson = req.filterAst() != null ? objectMapper.writeValueAsString(req.filterAst()) : null;

        UUID id = UUID.randomUUID();
        Instant now = Instant.now();
        jdbcTemplate.update("""
                INSERT INTO platform.worklist_saved_filter (
                    id, owner_user_id, class_name, filter_name, is_shared_role,
                    filter_ast, sort_by, sort_dir, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)
                ON CONFLICT (owner_user_id, class_name, filter_name)
                DO UPDATE SET is_shared_role = EXCLUDED.is_shared_role,
                              filter_ast = EXCLUDED.filter_ast,
                              sort_by = EXCLUDED.sort_by,
                              sort_dir = EXCLUDED.sort_dir,
                              updated_at = EXCLUDED.updated_at
                """,
                id,
                user.userId(),
                req.className(),
                req.filterName(),
                req.isSharedRole(),
                astJson,
                sortBy,
                sortDir,
                Timestamp.from(now),
                Timestamp.from(now)
        );

        return jdbcTemplate.queryForObject("""
                SELECT id, owner_user_id, class_name, filter_name, is_shared_role,
                       filter_ast, sort_by, sort_dir, updated_at
                FROM platform.worklist_saved_filter
                WHERE owner_user_id = ? AND class_name = ? AND filter_name = ?
                """, this::mapRow, user.userId(), req.className(), req.filterName());
    }

    @Transactional
    public int deleteFilter(UUID filterId, UserContext user) {
        return jdbcTemplate.update("""
                DELETE FROM platform.worklist_saved_filter
                WHERE id = ? AND owner_user_id = ?
                """, filterId, user.userId());
    }

    private SavedFilter mapRow(ResultSet rs, int rowNum) throws SQLException {
        ConditionNode ast = null;
        String rawAst = rs.getString("filter_ast");
        if (rawAst != null && !rawAst.isBlank()) {
            ast = objectMapper.readValue(rawAst, ConditionNode.class);
        }
        return new SavedFilter(
                rs.getObject("id", UUID.class),
                rs.getString("owner_user_id"),
                rs.getString("class_name"),
                rs.getString("filter_name"),
                rs.getString("is_shared_role"),
                ast,
                rs.getString("sort_by"),
                rs.getString("sort_dir"),
                rs.getTimestamp("updated_at").toInstant()
        );
    }
}
