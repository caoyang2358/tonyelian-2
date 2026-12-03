-- 表计累计读数（表码）。数值只增不减，用量由「后一次读数 - 前一次读数」得出。
--
-- 为什么单独建这一层：一期 dws_energy_day / dws_energy_hour 存的是差值结果，
-- 二期直接读它就等于只拿到结论，回答不了三个问题——这个数是从哪两个表码减出来的、
-- 中间换过表没有、倍率乘在里面没有。少抄一次也看不出来：差值表里那一格就是空的，
-- 而实际两个端点在，本可以照算。
--
-- IF NOT EXISTS：这张表在本机已按脚本手工建过一次（当时迁移未开），Flyway 里没有对应记录。
-- 补上版本号后如果直接 CREATE，会把「已存在」当成失败，而实际状态是正确的。
CREATE TABLE IF NOT EXISTS p2_meter_reading (
    reading_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    sensor_id BIGINT NOT NULL,
    reading_at DATETIME NOT NULL,
    -- 表码本身。用 20 位整数部分：大表跑的年份久了，位数不会不够。
    cumulative_value DECIMAL(20,6) NOT NULL,
    -- 抄这一笔时该表计的倍率（互感器 40/80 倍很常见）。倍率变更后新旧读数并存，
    -- 所以倍率跟着读数走，而不是只存在测点主数据上。
    multiplier DECIMAL(20,6) NOT NULL DEFAULT 1.000000,
    reading_source VARCHAR(16) NOT NULL DEFAULT 'SIMULATED',
    -- 换表后的第一条读数标 1：它相对上一块表的读数没有可比性，差值要从这条重新起算。
    meter_replaced BOOLEAN NOT NULL DEFAULT FALSE,
    note VARCHAR(200) NULL,
    recorded_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    -- 同一块表同一时刻只能有一个表码；重复导入按更新处理，不会把用量算成两倍。
    UNIQUE KEY uk_p2_reading (sensor_id, reading_at),
    KEY ix_p2_reading_at (reading_at),
    FOREIGN KEY (sensor_id) REFERENCES dim_sensor(sensor_id),
    CHECK (cumulative_value >= 0),
    CHECK (multiplier > 0),
    CHECK (reading_source IN ('SIMULATED', 'PHASE1', 'MANUAL')),
    CHECK (meter_replaced IN (0, 1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
