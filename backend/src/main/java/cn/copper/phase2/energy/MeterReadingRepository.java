package cn.copper.phase2.energy;

import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;

/**
 * 表计累计读数的读写。
 *
 * <p>读的一侧只做取数，不做判断；差值与边界规则都在 {@link MeterReadingDiff}，
 * 那里不查库，可以直接用构造好的边界用例验证。写的一侧只有模拟抄表在用，
 * 一期真实采集接通后改成从 {@code ods_sensor_data} 落读数即可，上层不用动。</p>
 */
@Repository
public class MeterReadingRepository {

    /** 读数在应用内一律按 Asia/Shanghai 理解：表码是本厂墙上的钟抄的，不是 UTC。 */
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final String SELECT_READINGS = """
            SELECT sensor_id, reading_at, cumulative_value, multiplier, reading_source, meter_replaced
              FROM p2_meter_reading
             WHERE sensor_id IN (%s) AND reading_at >= ? AND reading_at <= ?
             ORDER BY sensor_id, reading_at
            """;

    private static final String SELECT_LATEST = """
            SELECT sensor_id, reading_at, cumulative_value, multiplier, reading_source, meter_replaced
              FROM p2_meter_reading
             WHERE sensor_id = ?
             ORDER BY reading_at DESC
             LIMIT 1
            """;

    private static final String INSERT_READING = """
            INSERT INTO p2_meter_reading
                (sensor_id, reading_at, cumulative_value, multiplier, reading_source, meter_replaced)
            VALUES (?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE cumulative_value = VALUES(cumulative_value),
                                    multiplier = VALUES(multiplier)
            """;

    private final JdbcTemplate jdbc;

    public MeterReadingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 一块表计的一笔读数。
     *
     * @param readingAt   抄表时刻（整点）
     * @param cumulative  当时的表码
     * @param multiplier  当时的倍率
     * @param replaced    是否换表后的第一条
     */
    public record Reading(long sensorId, LocalDateTime readingAt, BigDecimal cumulative,
                          BigDecimal multiplier, String readingSource, boolean replaced) {}

    public boolean isEmpty() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM p2_meter_reading", Integer.class);
        return count == null || count == 0;
    }

    public List<Reading> readings(List<Long> sensorIds, LocalDateTime from, LocalDateTime to) {
        if (sensorIds.isEmpty()) return List.of();
        List<Object> args = new ArrayList<>(sensorIds);
        args.add(Timestamp.valueOf(from));
        args.add(Timestamp.valueOf(to));
        return jdbc.query(SELECT_READINGS.formatted(placeholders(sensorIds.size())),
                (rs, row) -> new Reading(
                        rs.getLong("sensor_id"),
                        rs.getTimestamp("reading_at").toLocalDateTime(),
                        rs.getBigDecimal("cumulative_value"),
                        rs.getBigDecimal("multiplier"),
                        rs.getString("reading_source"),
                        rs.getBoolean("meter_replaced")),
                args.toArray());
    }

    /** 按表计分组、按时间排序的读数索引，差值计算直接吃这个结构。 */
    public Map<Long, NavigableMap<LocalDateTime, Reading>> index(List<Long> sensorIds,
                                                                 LocalDateTime from, LocalDateTime to) {
        Map<Long, NavigableMap<LocalDateTime, Reading>> index = new HashMap<>();
        for (Reading reading : readings(sensorIds, from, to)) {
            index.computeIfAbsent(reading.sensorId(), key -> new TreeMap<>())
                    .put(reading.readingAt(), reading);
        }
        return index;
    }

    public Optional<Reading> latest(long sensorId) {
        List<Reading> rows = jdbc.query(SELECT_LATEST, (rs, row) -> new Reading(
                rs.getLong("sensor_id"),
                rs.getTimestamp("reading_at").toLocalDateTime(),
                rs.getBigDecimal("cumulative_value"),
                rs.getBigDecimal("multiplier"),
                rs.getString("reading_source"),
                rs.getBoolean("meter_replaced")), sensorId);
        return rows.stream().findFirst();
    }

    /** 某一笔读数的展示时间，带时区；给「数据更新时间」用。 */
    OffsetDateTime recordedAt(Reading reading) {
        return reading.readingAt().atZone(ZONE).toOffsetDateTime();
    }

    /** 幂等写入；同一块表的回填一次提交，避免全年读数逐行提交拖慢首次启动。 */
    @Transactional
    public int insertAll(List<Reading> rows) {
        if (rows.isEmpty()) return 0;
        int[] affected = jdbc.batchUpdate(INSERT_READING, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                Reading row = rows.get(i);
                ps.setLong(1, row.sensorId());
                ps.setTimestamp(2, Timestamp.valueOf(row.readingAt()));
                ps.setBigDecimal(3, row.cumulative());
                ps.setBigDecimal(4, row.multiplier());
                ps.setString(5, row.readingSource());
                ps.setBoolean(6, row.replaced());
            }

            @Override
            public int getBatchSize() {
                return rows.size();
            }
        });
        int total = 0;
        for (int count : affected) total += Math.max(count, 0);
        return total;
    }

    /**
     * 各能源车间总表的配置：车间、能源编码、倍率。
     *
     * <p>筛选口径与 {@code EnergySourceRepository.meters} 完全一致——车间级总表、非子表计、已启用。
     * 口径不一致会出现「统计说有这块表、抄表没给它记数」，页面就会莫名其妙缺一日数据。</p>
     */
    public List<MeterTarget> meterTargets() {
        return jdbc.query("""
                SELECT s.sensor_id, s.sensor_code, s.sensor_name, s.energy_multiplier, t.energy_code,
                       w.workshop_id, w.workshop_code, w.workshop_type
                  FROM dim_sensor s
                  JOIN dim_energy_type t ON t.energy_type_id = s.energy_type_id AND t.enabled = 1
                  JOIN dim_workshop w ON w.workshop_id = s.energy_workshop_id
                 WHERE s.enabled = 1
                   AND s.energy_scope_type = 'WORKSHOP'
                   AND s.parent_energy_sensor_id IS NULL
                   AND t.energy_code IN ('ELECTRICITY', 'WATER', 'GAS', 'COAL_GAS')
                 ORDER BY s.sensor_id
                """, (rs, row) -> new MeterTarget(
                rs.getLong("sensor_id"), rs.getString("sensor_code"), rs.getString("sensor_name"),
                rs.getBigDecimal("energy_multiplier"), rs.getString("energy_code"),
                rs.getLong("workshop_id"), rs.getString("workshop_code"), rs.getString("workshop_type")));
    }

    /**
     * 这些表计中已存在非模拟读数（真实采集或手工抄表）的表计 ID。
     *
     * <p>模拟同步只重写自己产生的读数；一旦某块表已有真实来源，就整块跳过，
     * 避免模拟值把真实表码覆盖掉。</p>
     */
    public List<Long> nonSimulatedSensors(List<Long> sensorIds) {
        if (sensorIds.isEmpty()) return List.of();
        List<Object> args = new ArrayList<>(sensorIds);
        return jdbc.queryForList(
                "SELECT DISTINCT sensor_id FROM p2_meter_reading"
                        + " WHERE reading_source <> 'SIMULATED' AND sensor_id IN ("
                        + placeholders(sensorIds.size()) + ") ORDER BY sensor_id",
                Long.class, args.toArray());
    }

    /**
     * @param multiplier 表计倍率，抄表时带进每一笔读数
     */
    public record MeterTarget(long sensorId, String sensorCode, String sensorName,
                              BigDecimal multiplier, String energyCode,
                              long workshopId, String workshopCode, String workshopType) {}

    private static String placeholders(int size) {
        return String.join(",", java.util.Collections.nCopies(size, "?"));
    }
}
