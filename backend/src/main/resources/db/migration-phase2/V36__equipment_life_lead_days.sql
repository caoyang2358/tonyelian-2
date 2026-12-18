-- 期限提醒：新增「设备预计寿命临期提前天数」设置项，明确临期判断标准。
-- 原实现里预计寿命固定按「到期前 365 天」评估，不可配置；现在把它变成与质保/维保同级的可调项。
-- 默认 90 天：避免把剩余近一年的设备直接判为临期（结项整改）；列允许 0（到期当天才提醒），上限 3650 天由服务层/约束兜底。
ALTER TABLE p2_reminder_setting
    ADD COLUMN equipment_life_lead_days INT NOT NULL DEFAULT 90 AFTER maintenance_lead_days;

ALTER TABLE p2_reminder_setting
    ADD CONSTRAINT chk_p2_reminder_life_lead CHECK (equipment_life_lead_days >= 0);
