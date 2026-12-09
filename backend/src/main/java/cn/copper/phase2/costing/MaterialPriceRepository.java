package cn.copper.phase2.costing;

import cn.copper.phase2.costing.MaterialPriceModels.PriceTarget;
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
 * 物料单价的存取。
 *
 * <p>只做读写，不判业务规则：能不能改、该不该提示「已有同日价格」由服务层决定，
 * 因为那些话是给人看的，放在 SQL 旁边迟早会写歪。</p>
 *
 * <p>查询一律按 {@code scope_key} 定位主体。表上这个生成列是
 * {@code COALESCE(material_id, 0)}：唯一索引里 NULL 互不相等，所以要生成一个可比较的键。
 * 2026-12-09 去掉「铜市场参考价」后，新写入的价必有 {@code material_id}，
 * 但表里还留着 {@code material_id IS NULL} 的历史行（scope_key = 0）——它们不再被任何
 * 查询读到，也不删：价格是估值依据，删掉一条，按它估过的数就解释不清了。</p>
 */
@Repository
public class MaterialPriceRepository {


    /** 一行价格。{@code current} 为 false 表示已被更正替换，仅供追溯。 */
    public record Row(long priceId, Long materialId, String materialType, LocalDate effectiveDate,
                      BigDecimal unitPriceYuanPerTon, Long supersedesPriceId, boolean current,
                      String reason, String operatorName, LocalDateTime recordedAt, long version,
                      String materialName, String materialCode, String specification) {
    }

    private static final String SELECT_COLUMNS = """
            SELECT material_price_id, material_id, material_type, effective_date,
                   unit_price_yuan_per_ton, supersedes_price_id, is_current, reason,
                   operator_name, recorded_at, version,
                   CAST(NULL AS CHAR) AS material_name, CAST(NULL AS CHAR) AS material_code,
                   CAST(NULL AS CHAR) AS specification
              FROM p2_material_price
            """;

    /**
     * 列表用：连物料名一起来，省得前端拿 materialId 再查一次。
     *
     * <p>只给列表用，{@link #lockRow} 仍走不带 join 的语句——行锁不该顺手锁住
     * {@code p2_material} 这个别人的表。</p>
     */
    private static final String SELECT_LIST = """
            SELECT p.material_price_id, p.material_id, p.material_type, p.effective_date,
                   p.unit_price_yuan_per_ton, p.supersedes_price_id, p.is_current, p.reason,
                   p.operator_name, p.recorded_at, p.version,
                   m.material_name, m.material_code, m.specification
              FROM p2_material_price p
              LEFT JOIN p2_material m ON m.material_id = p.material_id
            """;

    private static final RowMapper<Row> ROW_MAPPER = (rs, rowNum) -> {
        Timestamp recordedAt = rs.getTimestamp("recorded_at");
        return new Row(
                rs.getLong("material_price_id"),
                (Long) rs.getObject("material_id", Long.class),
                rs.getString("material_type"),
                rs.getDate("effective_date").toLocalDate(),
                rs.getBigDecimal("unit_price_yuan_per_ton"),
                (Long) rs.getObject("supersedes_price_id", Long.class),
                rs.getBoolean("is_current"),
                rs.getString("reason"),
                rs.getString("operator_name"),
                recordedAt == null ? null : recordedAt.toLocalDateTime(),
                rs.getLong("version"),
                null, null, null);
    };

    private static final RowMapper<Row> LIST_MAPPER = (rs, rowNum) -> {
        Timestamp recordedAt = rs.getTimestamp("recorded_at");
        return new Row(
                rs.getLong("material_price_id"),
                (Long) rs.getObject("material_id", Long.class),
                rs.getString("material_type"),
                rs.getDate("effective_date").toLocalDate(),
                rs.getBigDecimal("unit_price_yuan_per_ton"),
                (Long) rs.getObject("supersedes_price_id", Long.class),
                rs.getBoolean("is_current"),
                rs.getString("reason"),
                rs.getString("operator_name"),
                recordedAt == null ? null : recordedAt.toLocalDateTime(),
                rs.getLong("version"),
                rs.getString("material_name"),
                rs.getString("material_code"),
                rs.getString("specification"));
    };

    private final JdbcTemplate jdbc;

    public MaterialPriceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 分页列表。默认只给当前有效价，打开历史才连被同日重录替换的一起给。
     *
     * <p>只列具体物料的价：旧口径那条「铜市场参考价」（{@code material_id IS NULL}）
     * 概念已去掉，再列出来会让人以为还能维护它。</p>
     */
    public List<Row> search(String materialType, Long materialId, boolean includeHistory,
                            int offset, int size) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder(SELECT_LIST)
                .append(" WHERE p.material_id IS NOT NULL");
        if (materialType != null) {
            sql.append(" AND p.material_type = ?");
            args.add(materialType);
        }
        if (materialId != null) {
            sql.append(" AND p.material_id = ?");
            args.add(materialId);
        }
        if (!includeHistory) {
            sql.append(" AND p.is_current = 1");
        }
        sql.append(" ORDER BY p.effective_date DESC, p.material_price_id DESC LIMIT ? OFFSET ?");
        args.add(size);
        args.add(offset);
        return jdbc.query(sql.toString(), LIST_MAPPER, args.toArray());
    }

    public long count(String materialType, Long materialId, boolean includeHistory) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(*) FROM p2_material_price WHERE material_id IS NOT NULL");
        if (materialType != null) {
            sql.append(" AND material_type = ?");
            args.add(materialType);
        }
        if (materialId != null) {
            sql.append(" AND material_id = ?");
            args.add(materialId);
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

    /**
     * 可以维护单价的实体物料。
     *
     * <p>读 {@code p2_material} 但只读——物料主数据由订单与计划模块维护，这里只取
     * 「有哪几件含铜物料、各自什么规格」，不写。停用物料不出现：它已经没有库存，
     * 再给它维护价只会让清单更长。</p>
     */
    public List<PriceTarget> priceTargets() {
        return jdbc.query("""
                SELECT material_id, material_code, material_name, material_type, specification
                  FROM p2_material
                 WHERE enabled = 1 AND material_type IN ('COPPER_PLATE', 'COPPER_ROD', 'FINISHED_WIRE')
                 ORDER BY material_id
                """, (rs, rowNum) -> new PriceTarget(
                rs.getLong("material_id"),
                rs.getString("material_code"),
                rs.getString("material_name"),
                rs.getString("material_type"),
                MaterialPriceModels.labelOf(rs.getString("material_type")),
                rs.getString("specification")));
    }

    /** 某件物料是否还存在且启用。写入前校验，避免把价挂到一件不存在的物料上。 */
    public Optional<PriceTarget> priceTarget(long materialId) {
        return priceTargets().stream()
                .filter(target -> target.materialId() == materialId)
                .findFirst();
    }

    /** 同主体同生效日是否已有另一条当前有效价。 */
    public boolean existsCurrent(long scopeKey, LocalDate effectiveDate, Long excludePriceId) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT COUNT(*) FROM p2_material_price
                 WHERE scope_key = ? AND is_current = 1 AND effective_date = ?
                """);
        args.add(scopeKey);
        args.add(Date.valueOf(effectiveDate));
        if (excludePriceId != null) {
            sql.append(" AND material_price_id <> ?");
            args.add(excludePriceId);
        }
        Long total = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
        return total != null && total > 0;
    }

    /**
     * 某主体在某一天已生效的那条当前价。
     *
     * <p>用来实现「同一天重复录入时以新录的为准」：录入前先找出会被替换的那一条，
     * 停用并记为新品行的 {@code supersedes_price_id}。旧行整体保留，只退出当前有效集合。</p>
     */
    public Optional<Row> currentAt(long scopeKey, LocalDate effectiveDate) {
        return jdbc.query(SELECT_COLUMNS + """
                         WHERE scope_key = ? AND is_current = 1 AND effective_date = ?""",
                ROW_MAPPER, scopeKey, Date.valueOf(effectiveDate))
                .stream().findFirst();
    }

    /** 同主体中比给定日期更晚的下一条当前价生效日，用来算这次调价影响到哪一天为止。 */
    public Optional<LocalDate> nextEffectiveDate(long scopeKey, LocalDate after, Long excludePriceId) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT MIN(effective_date) FROM p2_material_price
                 WHERE scope_key = ? AND is_current = 1 AND effective_date > ?
                """);
        args.add(scopeKey);
        args.add(Date.valueOf(after));
        if (excludePriceId != null) {
            sql.append(" AND material_price_id <> ?");
            args.add(excludePriceId);
        }
        Date next = jdbc.queryForObject(sql.toString(), Date.class, args.toArray());
        return next == null ? Optional.empty() : Optional.of(next.toLocalDate());
    }

    /**
     * 某主体在给定日期生效的价格。
     *
     * <p>只认「当前有效」的行：被更正过的旧价即使生效日更近，也已经不代表任何一天的
     * 真实依据。取 {@code effective_date <= 当日} 的最近一条，就是那天该用的价。</p>
     */
    public Optional<Row> currentAsOf(long scopeKey, LocalDate on) {
        return jdbc.query(SELECT_COLUMNS + """
                 WHERE scope_key = ? AND is_current = 1 AND effective_date <= ?
                 ORDER BY effective_date DESC, material_price_id DESC LIMIT 1
                """, ROW_MAPPER, scopeKey, Date.valueOf(on)).stream().findFirst();
    }

    /**
     * 插入一条物料单价。
     *
     * <p>{@code materialId} 是基本类型：价必须挂在具体物料上，没有「不选物料」这种写法了。</p>
     */
    public long insert(long materialId, String materialType, LocalDate effectiveDate,
                       BigDecimal unitPriceYuanPerTon, Long supersedesPriceId, String reason,
                       String operatorName) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO p2_material_price
                        (material_id, material_type, effective_date, unit_price_yuan_per_ton,
                         supersedes_price_id, is_current, reason, operator_name, version, recorded_at)
                    VALUES (?, ?, ?, ?, ?, 1, ?, ?, 0, NOW(3))
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, materialId);
            ps.setString(2, materialType);
            ps.setDate(3, Date.valueOf(effectiveDate));
            ps.setBigDecimal(4, unitPriceYuanPerTon);
            if (supersedesPriceId == null) {
                ps.setNull(5, java.sql.Types.BIGINT);
            } else {
                ps.setLong(5, supersedesPriceId);
            }
            ps.setString(6, reason);
            ps.setString(7, operatorName);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("物料单价主键未返回。");
        }
        return key.longValue();
    }

    /** 停用一条价格；被更正的原行保留全部字段，只退出当前有效集合。 */
    public int deactivate(long priceId) {
        return jdbc.update("UPDATE p2_material_price SET is_current = 0 WHERE material_price_id = ?",
                priceId);
    }
}
