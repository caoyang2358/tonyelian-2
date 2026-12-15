#!/usr/bin/env python3
"""演示读数灌入脚本（S1-P09 最新值 / S1-P10 历史读数）。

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
  - 主体在正常范围内做缓慢正弦 + 小幅随机波动，约 3% 的采样点轻微超限，
    用于演示「异常可触发但不频繁」，不出现违背行业实际的离谱数值；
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


# 各参数类型的合理基准值（工业常识量级，非标准规定）：温度 ℃、压力 Pa、液位 %、速度、线径 mm、张力 N。
# 这些基准用于「参数定义里没有阈值」时的正常波动中心；有规则阈值时按规则阈值取值。
BASELINE_BY_CODE = {
    'temperature': 1090.0,   # 炉膛/保温类温度 ℃（铜液熔池量级）
    'level': 55.0,           # 液位 %
    'pressure': 120.0,       # 炉压 Pa（微正压）
    'speed': 15.0,           # 拉丝/牵引速度（m/s 或 m/min，按量级）
    'diameter': 8.0,         # 线径 mm
    'tension': 25.0,         # 张力 N
}


def _bounds(target: dict[str, str]) -> tuple[float, float, float, float, float]:
    """返回 (中心, 正常下限, 正常上限, 报警下限, 报警上限)。

    规则/参数定义里有正常区间就按它算；只有报警线没有正常区间时（例如 0~100℃ 的报警线、
    正常区间留空），取一个保守的正常带而不是把整个量程当正常——否则生成值会在 0~100
    之间大范围游走，贴近报警线，稍微波动就报警。
    都没有阈值时按参数类型的合理量程兜底。
    """
    normal_lower = target.get('normal_lower')
    normal_upper = target.get('normal_upper')
    alarm_lower = target.get('alarm_lower')
    alarm_upper = target.get('alarm_upper')
    if normal_lower is not None and normal_upper is not None and normal_upper > normal_lower:
        n_lo, n_hi = normal_lower, normal_upper
    else:
        # 只有报警线：正常带取报警线的 70%（下限到上限之间偏中间的一段），远离报警边界。
        a_lo_tmp = alarm_lower if alarm_lower is not None else None
        a_hi_tmp = alarm_upper if alarm_upper is not None else None
        if a_lo_tmp is not None and a_hi_tmp is not None:
            span = a_hi_tmp - a_lo_tmp
            n_lo = a_lo_tmp + span * 0.2
            n_hi = a_hi_tmp - span * 0.2
        elif a_hi_tmp is not None:
            n_lo, n_hi = a_hi_tmp * 0.3, a_hi_tmp * 0.7
        elif a_lo_tmp is not None:
            n_lo, n_hi = a_lo_tmp * 1.3, a_lo_tmp * 1.7
        else:
            base = BASELINE_BY_CODE.get(target.get('_code', ''), 50.0)
            n_lo, n_hi = base * 0.85, base * 1.15
    center = (n_lo + n_hi) / 2
    a_lo = alarm_lower if alarm_lower is not None else n_lo - (n_hi - n_lo) * 0.25
    a_hi = alarm_upper if alarm_upper is not None else n_hi + (n_hi - n_lo) * 0.25
    # 物理下限：温度、液位、线径、张力、炉压不能为负（避免出现 -5℃ 这种假读数）。
    if target.get('_code', '') in ('temperature', 'level', 'diameter', 'tension', 'pressure'):
        a_lo = max(a_lo, 0.0)
        n_lo = max(n_lo, 0.0)
    return center, n_lo, n_hi, a_lo, a_hi


def build_rows(count: int, interval_minutes: int, decimals: int,
               target: dict[str, str] | None = None) -> list[tuple[int, str, float, str]]:
    """按参数合理量程生成运行读数。

    - 主体围绕中心值做缓慢正弦 + 小幅随机波动，绝大多数采样落在正常范围内；
    - 只在极少数采样点（约 3%）让数值轻微越过报警阈值一点，用于演示「异常可触发但不频繁」；
    - 其余时间稳定在正常范围，不出现持续暴涨暴跌或违背行业实际的数值。
    """
    target = target or {}
    center, n_lo, n_hi, a_lo, a_hi = _bounds(target)
    amplitude = (n_hi - n_lo) * 0.28
    now = datetime.datetime.now()
    rows = []
    for index in range(count):
        minutes_ago = (count - index) * interval_minutes
        moment = (now - datetime.timedelta(minutes=minutes_ago)).strftime('%Y-%m-%d %H:%M:%S')
        value = center + amplitude * math.sin(index / 4) + random.uniform(-amplitude * 0.18, amplitude * 0.18)
        # 只有极少数点（间隔 >= 25 个采样才可能命中一次）轻微超限，避免报警刷屏。
        alarm_hit = index > 0 and index % 31 == 17
        if alarm_hit:
            # 哪侧有报警线就朝哪侧超：只有上限时不要去碰下限，反之亦然；
            # 两侧都有才随机挑一侧。
            has_low = a_lo is not None
            has_high = a_hi is not None
            if has_low and has_high:
                prefer_high = random.random() < 0.5
            else:
                prefer_high = has_high
            overshoot = (n_hi - n_lo) * 0.06
            value = (a_hi + overshoot) if prefer_high else (a_lo - overshoot)
        if not alarm_hit:
            # 把普通采样夹回正常带内（上下各留 5% 余量，避免刚好贴线被误判）。
            margin = (n_hi - n_lo) * 0.05
            value = max(n_lo - margin, min(n_hi + margin, value))
        # 物理下限：非负参数不允许生成负值；同时不能贴 0 太近（0℃/0mm 不合工艺常识）。
        if target.get('_code', '') in ('temperature', 'level', 'diameter', 'tension', 'pressure'):
            # 下限：正常带下沿的 60%；若正常带下沿就是 0，则取中心值的 50%，避免 0℃ / 0mm。
            base_lo = n_lo if n_lo > 0 else center * 0.5
            value = max(base_lo * 0.6, value)
        quality = 'UNCERTAIN' if index in (6, 14) else 'GOOD'
        rows.append((index, moment, round(value, decimals), quality))
    return rows


def seed(config: dict[str, str], args) -> None:
    target = resolve_target(config, args.sensor_code, args.parameter_code)
    target['_code'] = args.parameter_code
    decimals = int(target['places'])
    rows = build_rows(args.count, args.interval_minutes, decimals, target)
    # 最新值快照的 limit_status 必须按生成值是否超限判定，而不是写死 NORMAL；
    # 否则读数超限了页面还显示「正常」。
    center, n_lo, n_hi, a_lo, a_hi = _bounds(target)
    latest_value = rows[-1][2]
    limit_status = args.limit_status or ('ALARM' if (latest_value > a_hi or latest_value < a_lo) else (
        'WARNING' if (latest_value > n_hi or latest_value < n_lo) else 'NORMAL'))

    values = ',\n'.join(
        f"('{SEED_SOURCE}', 'seed-{args.sensor_code}-{args.parameter_code}-{index}', "
        f"'{args.sensor_code}', '{args.parameter_code}', '{moment}', {value}, NULL, "
        f"'{target['unit']}', '{quality}')"
        for index, moment, value, quality in rows)
    latest_index, latest_moment, latest_value, _ = rows[-1]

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
     {target['equipment_id']}, '{target['unit']}', {latest_value}, NULL,
     'GOOD', '{limit_status}', '{latest_moment}', NOW())
ON DUPLICATE KEY UPDATE
    unit_code = VALUES(unit_code), latest_value = VALUES(latest_value),
    latest_value_text = NULL, quality_status = VALUES(quality_status),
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
DELETE FROM ods_sensor_data
 WHERE source_system = '{SEED_SOURCE}'
   AND sensor_code = '{args.sensor_code}'
   AND parameter_code = '{args.parameter_code}';

DELETE FROM ads_parameter_monitor
 WHERE sensor_id = {target['sensor_id']} AND parameter_id = {target['parameter_id']};
"""
    if args.dry_run:
        print(sql)
        return
    run_sql(sql, config)
    print(f'已清理 {args.sensor_code} / {args.parameter_code} 的演示读数与最新值快照。')
    print('测点编码的冻结状态由 ods 记录决定，清理后可以再改编码或删除该测点。')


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
