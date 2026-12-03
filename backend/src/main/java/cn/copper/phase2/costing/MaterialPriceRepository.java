package cn.copper.phase2.costing;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 铜原材料单价的存取。
 *
 * <p>只做读写，不判业务规则：能不能改、该不该提示「已有同日价格」由服务层决定，
 * 因为那些话是给人看的，放在 SQL 旁边迟早会写歪。</p>
 */
@Repository
public class MaterialPriceRepository {

    /** 一行价格。{@code current} 为 false 表示已被更正替换，仅供追溯。 */
    public record Row(long priceId, String materialType, LocalDate effectiveDate,
                      BigDecimal unitPriceYuanPerTon, Long supersedesPriceId, boolean current,
                      String reason, String operatorName, LocalDateTime recordedAt, long version) {
    }

    private static final String SELECT_COLUMNS = """
            SELECT material_price_id, material_type, effective_date, unit_price_yuan_per_ton,
                   supersedes_price_id, is_current, reason, operator_name, recorded_at, version
              FROM p2_material_price
            """;

    private static final RowMapper<Row> ROW_MAPPER = (rs, rowNum) -> {
        Timestamp recordedAt = rs.getTimestamp("recorded_at");
        return new Row(
                rs.getLong("material_price_id"),
                rs.getString("material_type"),
                rs.getDate("effective_date").toLocalDate(),
                rs.getBigDecimal("unit_price_yuan_per_ton"),
                (Long) rs.getObject("supersedes_price_id", Long.class),
                rs.getBoolean("is_current"),
                rs.getString("reason"),
                rs.getString("operator_name"),
                recordedAt == null ? null : recordedAt.toLocalDateTime(),
                rs.getLong("version"));
    };

    private final JdbcTemplate jdbc;

    public MaterialPriceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 分页列表。默认只给当前有效价，打开历史才连被更正的一起给。 */
    public List<Row> search(String materialType, boolean includeHistory, int offset, int size) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder(SELECT_COLUMNS).append(" WHERE 1 = 1");
        if (materialType != null) {
            sql.append(" AND material_type = ?");
            args.add(materialType);
        }
        if (!includeHistory) {
            sql.append(" AND is_current = 1");
        }
        sql.append(" ORDER BY effective_date DESC, material_price_id DESC LIMIT ? OFFSET ?");
        args.add(size);
        args.add(offset);
        return jdbc.query(sql.toString(), ROW_MAPPER, args.toArray());
    }

    public long count(String materialType, boolean includeHistory) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM p2_material_price WHERE 1 = 1");
        if (materialType != null) {
            sql.append(" AND material_type = ?");
            args.add(materialType);
        }
        if (!includeHistory) {
            sql.append(" AND is_current = 1");
        }
        Long total = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
        return total == null ? 0 : total;
    }

    public Optional<Row> findRow(long priceId) {
        return jdbc.query(SELECT_COLUMNS + " WHERE material_price_id = ?", ROW_MAPPER, priceId)
                .stream().findFirst();
    }

    /** 更正前锁行：比对版本、停用原行、插入新行三步之间不允许别的交易插队。 */
    public Optional<Row> lockRow(long priceId) {
        return jdbc.query(SELECT_COLUMNS + " WHERE material_price_id = ? FOR UPDATE", ROW_MAPPER, priceId)
                .stream().findFirst();
    }

    /** 同物料同生效日是否已有另一条当前有效价。 */
    public boolean existsCurrent(String materialType, LocalDate effectiveDate, Long excludePriceId) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT COUNT(*) FROM p2_material_price
                 WHERE material_type = ? AND is_current = 1 AND effective_date = ?
                """);
        args.add(materialType);
        args.add(Date.valueOf(effectiveDate));
        if (excludePriceId != null) {
            sql.append(" AND material_price_id <> ?");
            args.add(excludePriceId);
        }
        Long total = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
        return total != null && total > 0;
    }

    /**
     * 某物料在某一天已生效的那条当前价。
     *
     * <p>用来实现「同一天重复录入时以新录的为准」：录入前先找出会被替换的那一条，
     * 停用并记为新品行的 {@code supersedes_price_id}。旧行整体保留，只退出当前有效集合。</p>
     */
    public Optional<Row> currentAt(String materialType, LocalDate effectiveDate) {
        return jdbc.query(SELECT_COLUMNS + """
                         WHERE material_type = ? AND is_current = 1 AND effective_date = ?""",
                ROW_MAPPER, materialType, Date.valueOf(effectiveDate))
                .stream().findFirst();
    }

    /** 同物料中比给定日期更晚的下一条当前价生效日，用来算这次调价影响到哪一天为止。 */
    public Optional<LocalDate> nextEffectiveDate(String materialType, LocalDate after, Long excludePriceId) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT MIN(effective_date) FROM p2_material_price
                 WHERE material_type = ? AND is_current = 1 AND effective_date > ?
                """);
        args.add(materialType);
        args.add(Date.valueOf(after));
        if (excludePriceId != null) {
            sql.append(" AND material_price_id <> ?");
            args.add(excludePriceId);
        }
        Date next = jdbc.queryForObject(sql.toString(), Date.class, args.toArray());
        return next == null ? Optional.empty() : Optional.of(next.toLocalDate());
    }

    /**
     * 某一物料在给定日期生效的价格。
     *
     * <p>只认「当前有效」的行：被更正过的旧价即使生效日更近，也已经不代表任何一天的
     * 真实依据。取 {@code effective_date <= 当日} 的最近一条，就是那天该用的价。</p>
     */
    public Optional<Row> currentAsOf(String materialType, LocalDate on) {
        return jdbc.query(SELECT_COLUMNS + """
                 WHERE material_type = ? AND is_current = 1 AND effective_date <= ?
                 ORDER BY effective_date DESC, material_price_id DESC LIMIT 1
                """, ROW_MAPPER, materialType, Date.valueOf(on)).stream().findFirst();
    }

    public long insert(String materialType, LocalDate effectiveDate, BigDecimal unitPriceYuanPerTon,
                       Long supersedesPriceId, String reason, String operatorName) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO p2_material_price
                        (material_type, effective_date, unit_price_yuan_per_ton, supersedes_price_id,
                         is_current, reason, operator_name, version, recorded_at)
                    VALUES (?, ?, ?, ?, 1, ?, ?, 0, NOW(3))
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, materialType);
            ps.setDate(2, Date.valueOf(effectiveDate));
            ps.setBigDecimal(3, unitPriceYuanPerTon);
            if (supersedesPriceId == null) {
                ps.setNull(4, java.sql.Types.BIGINT);
            } else {
                ps.setLong(4, supersedesPriceId);
            }
            ps.setString(5, reason);
            ps.setString(6, operatorName);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("铜价主键未返回。");
        }
        return key.longValue();
    }

    /** 停用一条价格；被更正的原行保留全部字段，只退出当前有效集合。 */
    public int deactivate(long priceId) {
        return jdbc.update("UPDATE p2_material_price SET is_current = 0 WHERE material_price_id = ?",
                priceId);
    }
}
