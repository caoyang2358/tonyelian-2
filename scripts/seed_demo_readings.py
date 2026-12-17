#!/usr/bin/env python3
"""静态历史样本（S1-P09 最新值 / S1-P10 历史读数），不回放历史报警。
实时演示请按 scripts/README.md 开启后端 PHASE2_DEMO_READINGS_ENABLED。

只用于本机演示与联调，不属于接口契约的一部分：

    python scripts/seed_demo_readings.py                  # 写入 20 条读数
    python scripts/seed_demo_readings.py --count 40       # 改条数
    python scripts/seed_demo_readings.py --sensor-code TEMP-002 --parameter-code temperature
    python scripts/seed_demo_readings.py --clean          # 按标记清理演示读数
    python scripts/seed_demo_readings.py --dry-run        # 只打印将要执行的 SQL

为什么要写两张表：
  ods_sensor_data        原始读数，P10 历史查询直接按 sensor_code+parameter_code 读它
  ads_parameter_monitor  最新值快照，P09 **只读这张汇总表**，不读原始表
只灌 ods 的话，历史有数据、最新值仍然显示"待数据"，看起来像接口坏了。

所有演示行都带 source_system='DEMO-SEED'，--clean 按这个标记删除，
不会碰到真实采集数据。注意：一旦某测点有了 ods 记录，按 S1-P05 的规则
它的编码会被冻结、也不能再物理删除，所以造数据请挑肯定要保留的测点。

数值口径（结项整改）：
  - 按参数的正常/报警阈值（无阈值时按参数类型的合理量程）生成，限制上下限；
  - 主体在正常范围内做缓慢正弦 + 小幅随机波动，少量历史采样点轻微超限；
  - 最新值快照的 limit_status 按生成值是否超限自动判定（也可用 --limit-status 指定）。
"""

import argparse
import datetime
import math
import os
import random
import subprocess
import sys

from db_env import load_config, preflight

SEED_SOURCE = 'DEMO-SEED'


def sql_str(value: str | None) -> str:
    """把 Python 字符串转成 SQL 字面量；None 写成 NULL。仅用于本脚本内部拼接，非接口输入。"""
    if value is None:
        return 'NULL'
    return "'" + value.replace("\\", "\\\\").replace("'", "''") + "'"


def run_sql(sql: str, config: dict[str, str], tuple_only: bool = False) -> str:
    args = [config['bin'], '-h', config['host'], '-P', str(config['port']),
            '-u', config['user'], '--default-character-set=utf8mb4']
    if tuple_only:
        args += ['-N', '-B']
    args.append(config['name'])
    completed = subprocess.run(args, input=sql, text=True, capture_output=True,
                               env={**os.environ, 'MYSQL_PWD': config['password']})
    if completed.returncode != 0:
        raise SystemExit(f'执行 SQL 失败：{completed.stderr.strip()}')
    return completed.stdout


def resolve_rule_bounds(config: dict[str, str], parameter_id: str) -> tuple[float | None, float | None, float | None, float | None]:
    """取该参数当前启用的规则版本阈值（最新一版）；都没有时返回 None。

    演示读数必须服从已配置的报警规则，否则会出现「规则 0~100℃、生成值 1090℃」这种
    全部超限、报警刷屏的假数据。
    """
    sql = f"""
        SELECT normal_lower, normal_upper, alarm_lower, alarm_upper
          FROM p2_alert_rule_version
         WHERE parameter_id = {parameter_id} AND enabled = 1
         ORDER BY rule_version DESC LIMIT 1;
    """
    output = run_sql(sql, config, tuple_only=True).strip()
    if not output:
        return None, None, None, None
    values = output.split('\t')
    def num(text: str) -> float | None:
        return None if text in ('NULL', '') else float(text)
    return num(values[0]), num(values[1]), num(values[2]), num(values[3])


def resolve_target(config: dict[str, str], sensor_code: str, parameter_code: str) -> dict[str, str]:
    sql = f"""
        SELECT s.sensor_id, s.sensor_name, s.equipment_id, e.workshop_id,
               p.parameter_id, p.parameter_name, p.unit_code, p.decimal_places,
               p.normal_lower_limit, p.normal_upper_limit, p.alarm_lower_limit, p.alarm_upper_limit
          FROM dim_sensor s
          JOIN dim_sensor_parameter p ON p.sensor_id = s.sensor_id
          JOIN dim_equipment e ON e.equipment_id = s.equipment_id
         WHERE s.sensor_code = '{sensor_code}' AND p.parameter_code = '{parameter_code}';
    """
    output = run_sql(sql, config, tuple_only=True).strip()
    if not output:
        raise SystemExit(f'没有找到测点 {sensor_code} 下的参数 {parameter_code}，请先确认编码。')
    fields = output.split('\t')
    (sensor_id, sensor_name, equipment_id, workshop_id, parameter_id, parameter_name,
     unit, places, normal_lower, normal_upper, alarm_lower, alarm_upper) = (fields + [None] * 12)[:12]
    # 规则版本里的阈值优先于参数定义里的阈值：参数定义常常是空的，真正判断报警的是规则版本。
    rule_nl, rule_nu, rule_al, rule_au = resolve_rule_bounds(config, parameter_id)
    def pick(rule_value, param_value):
        if rule_value is not None:
            return rule_value
        if param_value not in (None, 'NULL'):
            return float(param_value)
        return None
    return {
        'sensor_id': sensor_id, 'sensor_name': sensor_name,
        'equipment_id': equipment_id, 'workshop_id': workshop_id,
        'parameter_id': parameter_id, 'parameter_name': parameter_name,
        'unit': unit if unit != 'NULL' else '', 'places': places,
        'normal_lower': pick(rule_nl, normal_lower),
        'normal_upper': pick(rule_nu, normal_upper),
        'alarm_lower': pick(rule_al, alarm_lower),
        'alarm_upper': pick(rule_au, alarm_upper),
    }


# 各参数类型的合理基准值（铜杆连铸连轧 / 铜丝拉丝工艺常识量级，非现场实测）：
#   温度 ℃：熔化炉铜液 1080~1200、保温炉 1050~1120；熔体温度低于 1080 会因流动性差
#           造成浇铸冷隔，高于 1200 则氧化渣激增、炉衬侵蚀加快。
#   炉压 Pa：炉门微正压 50~200 Pa 防止外界冷空气倒吸。
#   液位 %：熔池液位 40~70%。
#   线径 mm：Φ8 铜杆、Φ2.6/2.0/1.8 铜丝，取 Φ2.0 附近作量级基准。
#   速度/张力：随规格和机型变化大，只取量级（有规则阈值时按规则阈值取值）。
# 这些基准只用于「参数定义里没有阈值」时的正常波动中心；有规则阈值时按规则阈值取值。
# 同一参数类型在不同设备/规格上量级差别很大（Φ8 铜杆 vs Φ1.8 铜丝；m/min vs m/s），
# 光按参数类型给一个基准会把所有线径都生成 2.8mm、把牵引速度生成 15m/s 这种现场不会出现
# 的读数。因此按「测点编号」优先、参数类型兜底取值。
BASELINE_BY_CODE = {
    'temperature': 1090.0,   # 炉膛/保温类温度 ℃
    'level': 55.0,           # 液位 %
    'pressure': 120.0,       # 炉压 Pa（微正压）
    'speed': 15.0,           # 拉丝/牵引速度（量级，m/s 或 m/min 按机型）
    'diameter': 2.8,         # 线径 mm（Φ8 铜杆 ~ Φ1.8 铜丝 的中段）
    'tension': 25.0,         # 张力 N
}

# 按测点编号的基准（单位/规格明确、现场口径一致）：见一期元数据 002 号种子。
BASELINE_BY_SENSOR = {
    'TEMP-001': 1085.0,      # 炉膛上部温度 ℃
    'TEMP-002': 1090.0,      # 炉膛中部温度 ℃
    'TEMP-003': 1095.0,      # 炉膛底部温度 ℃（略高于上部，符合熔池分层）
    'TEMP-004': 1080.0,      # 保温温度 ℃
    'PRESS-001': 120.0,      # 炉压 Pa（微正压）
    'LEVEL-001': 55.0,       # 熔化炉铜液液位 %
    'LEVEL-002': 55.0,       # 保温炉铜液液位 %
    'DIAM-ROD-001': 8.0,     # 轧制出口线径 mm
    'DIAM-WIRE-002': 2.8,    # 出线线径 mm（Φ2.6 附近）
    'SPEED-001': 1.2,        # 牵引速度 m/min
    'SPEED-003': 12.0,       # 3# 拉丝线速度 m/s
    'SPEED-004': 12.0,       # 1# 拉丝线速度 m/s
    'SPEED-005': 12.0,       # 2# 拉丝线速度 m/s
    'TENSION-003': 22.0,     # 3# 拉丝张力 N
    'TENSION-004': 22.0,     # 1# 拉丝张力 N
    'TENSION-005': 22.0,     # 2# 拉丝张力 N
}

# 某些参数类型的单侧量程约束：引擎算量程时兜底的上限（避免生成 0~100mm 的线径）。
ABSOLUTE_CAP_BY_CODE = {
    'diameter': 15.0,        # 线径 mm，Φ8 铜杆到 Φ1.8 铜丝，上限取 15
    'pressure': 600.0,       # 炉压 Pa
    'level': 100.0,          # 液位 %
    'tension': 200.0,        # 张力 N
    'temperature': 1400.0,   # 温度 ℃
    'speed': 60.0,           # 速度（m/s 或 m/min 量级）
}

# 演示值标注：没有规则阈值、只靠量级兜底生成时，在快照备注里写明「演示值待现场核实」。
# 当前一期元数据里阈值列全空、告警规则也多为演示规则，直接拿它生成会与工艺常识冲突
# （例如 0~80℃ 的炉温规则、0~80mm 的线径规则）。有真实阈值后，seed_demo_readings 会把
# 该参数当作「已核实」不再标注。


def baseline_of(target: dict[str, str]) -> float:
    """取该参数在没有可信阈值时的基准值：先按测点编号，再按参数类型，最后 50。"""
    sensor_code = target.get('_sensor_code', '')
    if sensor_code in BASELINE_BY_SENSOR:
        return BASELINE_BY_SENSOR[sensor_code]
    return BASELINE_BY_CODE.get(target.get('_code', ''), 50.0)


def _plausibility_cap(target: dict[str, str]) -> float | None:
    """量级上限：引擎给的阈值如果超出该参数类型的物理量级，视为配置错误，
    改用基准值生成并在备注中标注「演示值」，不再按错误的阈值生成。"""
    return ABSOLUTE_CAP_BY_CODE.get(target.get('_code', ''))


def _bounds(target: dict[str, str]) -> tuple[float, float, float, float, float, bool]:
    """返回 (中心, 正常下限, 正常上限, 报警下限, 报警上限, 是否演示值)。

    规则/参数定义里有正常区间就按它算；只有报警线没有正常区间时，按基准值取一个
    保守的正常带——否则生成值会在 0~100 之间大范围游走，贴近报警线，稍微波动就报警。
    都没有阈值时按「测点编号优先」的量级基准兜底，并在返回值里标记为演示值。
    """
    normal_lower = target.get('normal_lower')
    normal_upper = target.get('normal_upper')
    alarm_lower = target.get('alarm_lower')
    alarm_upper = target.get('alarm_upper')
    code = target.get('_code', '')
    base = baseline_of(target)
    cap = _plausibility_cap(target)
    demo = (normal_lower is None and normal_upper is None
            and alarm_lower is None and alarm_upper is None)

    # 规则给的阈值超出该参数类型的物理量级、或与该类型基准值完全不在一个量级
    # （例如 0~80℃ 的炉温规则 vs 熔化炉 1080℃ 的工艺量级）→ 判定为演示规则 / 配置错误，
    # 改用按测点编号的量级基准生成，并在备注里标记为演示值。
    over_cap = True
    if cap is not None:
        given = [v for v in (normal_lower, normal_upper, alarm_lower, alarm_upper) if v is not None]
        over_cap = any(v < 0 or v > cap for v in given)
        if not over_cap and given:
            # 阈值上限远低于基准值的一半 → 规则量级不对（0~80℃ vs 1080℃）。
            top = max(given)
            if top < base * 0.5:
                over_cap = True
    if over_cap:
        demo = True
        n_lo, n_hi = base * 0.85, base * 1.15
        a_lo = base * 0.72
        a_hi = base * 1.28
    elif normal_lower is not None and normal_upper is not None and normal_upper > normal_lower:
        n_lo, n_hi = normal_lower, normal_upper
    else:
        # 只有报警线：按基准值取保守正常带（±15%），报警线各外扩 28% 作上限用。
        if cap is None:
            demo = True
        n_lo, n_hi = base * 0.85, base * 1.15
        if alarm_lower is not None and alarm_upper is not None:
            # 有两侧报警线且量级合理：正常带取报警线的 70% 中间段
            span = alarm_upper - alarm_lower
            n_lo = alarm_lower + span * 0.2
            n_hi = alarm_upper - span * 0.2
        elif alarm_upper is not None:
            n_lo, n_hi = alarm_upper * 0.3, alarm_upper * 0.7
        elif alarm_lower is not None:
            n_lo, n_hi = alarm_lower * 1.3, alarm_lower * 1.7
        else:
            n_lo, n_hi = base * 0.85, base * 1.15

    if cap is not None and not over_cap:
        # 有可信阈值但量级被兜底在物理上限内
        n_lo = min(max(n_lo, 0.0), cap)
        n_hi = min(max(n_hi, n_lo), cap)
    center = (n_lo + n_hi) / 2
    a_lo = alarm_lower if (alarm_lower is not None and not over_cap) else n_lo - (n_hi - n_lo) * 0.25
    a_hi = alarm_upper if (alarm_upper is not None and not over_cap) else n_hi + (n_hi - n_lo) * 0.25
    # 物理下限：温度、液位、线径、张力、炉压不能为负（避免出现 -5℃ 这种假读数）。
    if code in ('temperature', 'level', 'diameter', 'tension', 'pressure'):
        a_lo = max(a_lo, 0.0)
        n_lo = max(n_lo, 0.0)
    return center, n_lo, n_hi, a_lo, a_hi, demo


def build_rows(count: int, interval_minutes: int, decimals: int,
               target: dict[str, str] | None = None) -> list[tuple[int, str, float, str]]:
    """按参数合理量程生成运行读数。

    - 主体围绕中心值做缓慢正弦 + 小幅随机波动，绝大多数采样落在正常范围内；
    - 只在极少数采样点（约 3%）让数值轻微越过报警阈值一点，用于演示「异常可触发但不频繁」；
    - 其余时间稳定在正常范围，不出现持续暴涨暴跌或违背行业实际的数值。
    """
    target = target or {}
    center, n_lo, n_hi, a_lo, a_hi, _demo = _bounds(target)
    # 有可信阈值时振幅按区间一半，演示相对抖动不超过中心值 ±5%（缓慢正弦 + 小幅随机）。
    if _demo:
        # 演示值窄幅波动：正弦按 index 均分 3 个周期，幅度取中心值 4%，
        # 随机抖动 ±0.5%，整体落在中心值 ±5% 内，不出现 1050℃ 的低谷。
        amplitude = center * 0.04
        phase_div = 3.0
    else:
        amplitude = (n_hi - n_lo) * 0.28
        phase_div = 4.0
    now = datetime.datetime.now()
    rows = []
    for index in range(count):
        minutes_ago = (count - index) * interval_minutes
        moment = (now - datetime.timedelta(minutes=minutes_ago)).strftime('%Y-%m-%d %H:%M:%S')
        key = 'random'
        noise = random.uniform(-amplitude * 0.18, amplitude * 0.18)
        raw = center + amplitude * math.sin(index / phase_div) + noise
        alarm_hit = index > 0 and index % 31 == 17
        if _demo:
            # 演示值没有可信阈值：不制造伪告警，也不按错误阈值拉伸。
            if alarm_hit:
                value = center * (1.09 if (index // 31) % 2 == 0 else 0.91)
            else:
                value = max(center * 0.95, min(center * 1.05, raw))
        elif alarm_hit:
            # 有可信报警线：哪侧有公告线就朝哪侧超；两侧都有才随机挑一侧。
            has_low = a_lo is not None
            has_high = a_hi is not None
            prefer_high = random.random() < 0.5 if (has_low and has_high) else has_high
            overshoot = (n_hi - n_lo) * 0.06
            value = (a_hi + overshoot) if prefer_high else (a_lo - overshoot)
            # 超限幅度不超过中心值的 8%，避免出现 821℃ 这种偏离工艺量级过远的假读数。
            value = min(value, center * 1.08) if prefer_high else max(value, center * 0.92)
        else:
            # 把普通采样夹回正常带内（上下各留 5% 余量，避免刚好贴线被误判）。
            margin = (n_hi - n_lo) * 0.05
            value = max(n_lo - margin, min(n_hi + margin, raw))
            # 物理下限：非负参数不允许生成负值；同时不能贴 0 太近（0℃/0mm 不合工艺常识）。
            # 下限：正常带下沿的 60%；若正常带下沿就是 0，则取中心值的 50%。
            if target.get('_code', '') in ('temperature', 'level', 'diameter', 'tension', 'pressure'):
                base_lo = n_lo if n_lo > 0 else center * 0.5
                value = max(base_lo * 0.6, value)
        quality = 'UNCERTAIN' if index in (6, 14) else 'GOOD'
        rows.append((index, moment, round(value, decimals), quality))
    return rows


def seed(config: dict[str, str], args) -> None:
    target = resolve_target(config, args.sensor_code, args.parameter_code)
    protected = run_sql(f"""
        SELECT EXISTS (
            SELECT 1 FROM ods_sensor_data WHERE sensor_code={sql_str(args.sensor_code)}
             AND parameter_code={sql_str(args.parameter_code)} AND source_system <> '{SEED_SOURCE}'
        ) OR EXISTS (
            SELECT 1 FROM ads_parameter_monitor m WHERE m.parameter_id={target['parameter_id']}
              AND NOT EXISTS (SELECT 1 FROM ods_sensor_data d WHERE d.source_system='{SEED_SOURCE}'
                 AND d.sensor_code={sql_str(args.sensor_code)} AND d.parameter_code={sql_str(args.parameter_code)}
                 AND d.collect_time=m.latest_collect_time AND d.value_num=m.latest_value)
        );
    """, config, tuple_only=True).strip()
    if protected == '1':
        raise SystemExit('此参数已有实时模拟、其他来源读数或未知快照，静态脚本不覆盖。')
    target['_code'] = args.parameter_code
    target['_sensor_code'] = args.sensor_code
    decimals = int(target['places'])
    rows = build_rows(args.count, args.interval_minutes, decimals, target)
    # 最新值快照的 limit_status 必须按生成值是否超限判定，而不是写死 NORMAL；
    # 否则读数超限了页面还显示「正常」。
    center, n_lo, n_hi, a_lo, a_hi, demo_bound = _bounds(target)
    latest_value = rows[-1][2]
    if demo_bound:
        # 没有可信阈值 → 不做伪超限判定，快照限值状态记正常（备注里写明是演示值）。
        limit_status = args.limit_status or 'NORMAL'
    else:
        limit_status = args.limit_status or ('ALARM' if (latest_value > a_hi or latest_value < a_lo) else (
            'WARNING' if (latest_value > n_hi or latest_value < n_lo) else 'NORMAL'))

    values = ',\n'.join(
        f"('{SEED_SOURCE}', 'seed-{args.sensor_code}-{args.parameter_code}-{index}', "
        f"'{args.sensor_code}', '{args.parameter_code}', '{moment}', {value}, NULL, "
        f"'{target['unit']}', '{quality}')"
        for index, moment, value, quality in rows)
    latest_index, latest_moment, latest_value, _ = rows[-1]
    # 演示值备注：没有可信阈值、靠量级基准生成的读数，在快照备注里写明「演示值」，
    # 页面/接口原样显示，不做静默填写；有真实阈值后自动去掉。
    if demo_bound:
        demo_note = f"演示值（无有效阈值，按{target['_code']}量级 {round(center, 4)} 生成，待现场核实）"
    else:
        demo_note = None

    sql = f"""
DELETE FROM ods_sensor_data
 WHERE source_system = '{SEED_SOURCE}'
   AND sensor_code = '{args.sensor_code}'
   AND parameter_code = '{args.parameter_code}';

INSERT INTO ods_sensor_data
    (source_system, source_record_id, sensor_code, parameter_code, collect_time,
     value_num, value_text, source_unit, quality_code)
VALUES
{values};

INSERT INTO ads_parameter_monitor
    (sensor_id, parameter_id, workshop_id, equipment_id, unit_code,
     latest_value, latest_value_text, quality_status, limit_status,
     latest_collect_time, refresh_time)
VALUES
    ({target['sensor_id']}, {target['parameter_id']}, {target['workshop_id']},
     {target['equipment_id']}, '{target['unit']}', {latest_value}, {sql_str(demo_note)},
     'GOOD', '{limit_status}', '{latest_moment}', NOW())
ON DUPLICATE KEY UPDATE
    unit_code = VALUES(unit_code), latest_value = VALUES(latest_value),
    latest_value_text = VALUES(latest_value_text), quality_status = VALUES(quality_status),
    limit_status = VALUES(limit_status), latest_collect_time = VALUES(latest_collect_time),
    refresh_time = VALUES(refresh_time);
"""
    if args.dry_run:
        print(sql)
        return
    run_sql(sql, config)
    print(f'已写入 {args.count} 条读数：{args.sensor_code} / {args.parameter_code}'
          f'（{target["sensor_name"]} · {target["parameter_name"]}，单位 {target["unit"] or "无"}）')
    print(f'最新值快照 → {latest_value} @ {latest_moment}')


def clean(config: dict[str, str], args) -> None:
    target = resolve_target(config, args.sensor_code, args.parameter_code)
    sql = f"""
DELETE m FROM ads_parameter_monitor m
 JOIN ods_sensor_data d ON d.collect_time=m.latest_collect_time AND d.value_num=m.latest_value
 WHERE m.sensor_id = {target['sensor_id']} AND m.parameter_id = {target['parameter_id']}
   AND d.source_system = '{SEED_SOURCE}'
   AND d.sensor_code = {sql_str(args.sensor_code)} AND d.parameter_code = {sql_str(args.parameter_code)};

DELETE FROM ods_sensor_data
 WHERE source_system = '{SEED_SOURCE}'
   AND sensor_code = '{args.sensor_code}'
   AND parameter_code = '{args.parameter_code}';

"""
    if args.dry_run:
        print(sql)
        return
    run_sql(sql, config)
    print(f'已清理 {args.sensor_code} / {args.parameter_code} 的演示读数与最新值快照。')
    print('仅清理匹配的静态样本。仍有采集历史的测点会保留编码保护。')


def main() -> int:
    parser = argparse.ArgumentParser(description='灌入或清理演示读数（P09/P10）')
    parser.add_argument('--sensor-code', default='TEMP-001')
    parser.add_argument('--parameter-code', default='temperature')
    parser.add_argument('--count', type=int, default=20)
    parser.add_argument('--interval-minutes', type=int, default=3)
    parser.add_argument('--limit-status', default=None,
                        choices=['NORMAL', 'WARNING', 'ALARM', 'UNKNOWN'],
                        help='最新值快照的限值状态；不传时按生成值是否超限自动判定')
    parser.add_argument('--clean', action='store_true')
    parser.add_argument('--dry-run', action='store_true')
    args = parser.parse_args()

    if args.count <= 0:
        raise SystemExit('--count 必须大于 0。')

    config = load_config()
    if not config['name'] or not config['user']:
        raise SystemExit('数据库连接信息不完整，请检查 .env 的 DB_NAME / DB_USER。')

    # 先探库再改数据：端口不对时立刻退出，不写半套演示读数。
    preflight(config)

    random.seed(20261104)
    if args.clean:
        clean(config, args)
    else:
        seed(config, args)
    return 0


if __name__ == '__main__':
    sys.exit(main())
