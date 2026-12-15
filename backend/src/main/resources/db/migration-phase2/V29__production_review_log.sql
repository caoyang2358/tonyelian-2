-- 生产记录闭环：核对历史留痕。
--
-- 会议口径：核对时发现数量不对可以改，库存以最后一次填的为准。
-- 既然允许反复核对，就必须回答「核过几次、每次是谁、核成多少」，
-- 否则「以最新一次为准」之后无法追溯前一次核定的是什么数值。
--
-- 1) 每次「核对确认并入库」写一条历史，同车间同日按核对顺序编号。
-- 2) changed_ton 记录与上一次核定的差额：第一次等于核定值，之后等于增减量，
--    正好能看出重新核对把库存推动了多少。
-- 3) 只追加不更新，核对历史不可篡改。
--
-- 幂等：建表用 IF NOT EXISTS；回填用 ON DUPLICATE KEY 吃掉
-- (workshop_id, actual_date, sequence_no) 的唯一键冲突，重放不会插重复、也不会失败。

CREATE TABLE IF NOT EXISTS p2_production_review_log (
    review_log_id BIGINT NOT NULL AUTO_INCREMENT,
    workshop_id BIGINT NOT NULL,
    actual_date DATE NOT NULL,
    sequence_no INT NOT NULL,
    source_revision BIGINT NOT NULL,
    reviewed_outputs INT NOT NULL DEFAULT 0,
    qualified_ton DECIMAL(18,3) NOT NULL,
    pending_ton DECIMAL(18,3) NOT NULL DEFAULT 0,
    rejected_ton DECIMAL(18,3) NOT NULL DEFAULT 0,
    changed_ton DECIMAL(18,3) NOT NULL DEFAULT 0,
    reviewed_by VARCHAR(100) NOT NULL,
    reviewed_at DATETIME(3) NOT NULL,
    request_id VARCHAR(64) NULL,
    PRIMARY KEY (review_log_id),
    UNIQUE KEY uk_p2_review_log_seq (workshop_id, actual_date, sequence_no),
    KEY ix_p2_review_log_date (workshop_id, actual_date, reviewed_at),
    CONSTRAINT fk_p2_review_log_workshop FOREIGN KEY (workshop_id) REFERENCES dim_workshop (workshop_id),
    CONSTRAINT ck_p2_review_log_seq CHECK (sequence_no >= 1),
    CONSTRAINT ck_p2_review_log_ton CHECK (qualified_ton >= 0 AND pending_ton >= 0 AND rejected_ton >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 历史回填：已核对过的车间日，按现有确认信息补一条第 1 次核对记录。
INSERT INTO p2_production_review_log
    (workshop_id, actual_date, sequence_no, source_revision, reviewed_outputs,
     qualified_ton, pending_ton, rejected_ton, changed_ton, reviewed_by, reviewed_at)
SELECT s.workshop_id, s.actual_date, 1, s.confirmed_source_revision, 0,
       COALESCE((SELECT SUM(o.qualified_quantity_ton) FROM p2_output_record o
                 WHERE o.workshop_id = s.workshop_id AND o.actual_date = s.actual_date
                   AND o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL
                   AND o.review_state = 'CONFIRMED'), 0),
       0, 0,
       COALESCE((SELECT SUM(o.qualified_quantity_ton) FROM p2_output_record o
                 WHERE o.workshop_id = s.workshop_id AND o.actual_date = s.actual_date
                   AND o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL
                   AND o.review_state = 'CONFIRMED'), 0),
       s.confirmed_by, s.confirmed_at
FROM p2_production_day_status s
WHERE s.confirmed_source_revision IS NOT NULL AND s.confirmed_by IS NOT NULL
ON DUPLICATE KEY UPDATE review_log_id = review_log_id;
