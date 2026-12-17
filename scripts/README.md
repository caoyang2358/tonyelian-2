# 统一脚本

在 phase2 根目录打开 PowerShell，运行 `powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\Start-Dev.ps1`。

| 脚本 | 用途 |
| --- | --- |
| Initialize-Database.ps1 | 初始化/复用独立 MySQL 13307；只为全新空库导入一次元数据 |
| Build-Project.ps1 | npm ci、前端测试/构建、后端 Maven verify |
| Start-Dev.ps1 | 默认先初始化数据库、构建、后台启动并验收；-SkipBuild 跳过构建；-ExternalDatabase 只连接用户配置的开发库 |
| Check-Dev.ps1 | 实际请求前端、live、ready、overview及代理设备接口 |
| Stop-Dev.ps1 | 仅停本工程进程，保留数据库文件；-KeepDatabase 保持数据库运行 |
| Common.ps1 | 受限 .env 加载、MySQL客户端、进程归属、编码及端口检查工具 |
| Add-AlertEvent.ps1 | 手工补一条异常事件（演示用）：自动补规则版本、校验"同一参数只能一条未结束事件" |
| maven-settings.xml | 本次构建使用 Maven Central，不修改全局镜像设置 |

完整前提、数据库连接、首次/重复启动和故障处理见[根说明](../README.md)。脚本支持 Windows PowerShell 5.1 / PowerShell 7；不能直接在 Linux shell 中执行。其他平台可按前后端说明手工启动，并提供独立 MySQL 开发库。

## 测点实时模拟与自动报警

演示前备份独立开发库。模拟默认关闭。项目已运行时先用 `.\scripts\Stop-Dev.ps1 -KeepDatabase` 停止前后端，再在项目根目录运行以下命令。

```powershell
$env:PHASE2_DEMO_READINGS_ENABLED = 'true'
.\scripts\Start-Dev.ps1
```

1. 在「设备管理 → 1#熔化炉 → 测点」展开温度测点，查看最新读数、历史和规则。设备组网中已放置的测点也能查看相同读数。
2. 在「运维管理 → 异常事件提醒」查看标有「模拟采集」的事件。详情中的读数编号对应触发时的原始记录。恢复后到「历史异常事件」查看。
3. 默认每 10 秒采集一次，可用 `PHASE2_DEMO_READINGS_INTERVAL_MS` 调整间隔。每 12 次采集轮换一个有报警阈值的参数，使其连续 4 次超限。读数、最新值和报警判定按参数在同一事务内完成。持续超限期间同一参数最多有一条进行中事件。回到报警范围内只自动结束匹配的模拟事件，保留人工补录、其他来源事件和维修工单。

仅在 development 环境的本机独立库 `copper_phase2_dev` 或集成测试库 `copper_phase2_demo_test` 启用。`-ExternalDatabase` 会关闭模拟。只采集已启用、来源为 `DEV_DEMO_METADATA`、类型和单位受支持的非能源测点，跳过已有其他来源读数的参数。仅在没有任何规则版本时写入初始演示规则，已有规则即使停用也会保留。演示阈值不能作为现场依据。

停止模拟时将开关设为 `'false'` 并重启前后端。运行期间会持续写入 `DEMO-LIVE` 读数。停止后历史仍保留，已有采集记录的测点受编码修改和物理删除限制。`seed_demo_readings.py` 只用于静态历史样本（`DEMO-SEED`），不触发报警，`--clean` 不清理实时模拟。

## 手工补录异常事件

只有需要手工补录或单独测试时才使用以下入口。演示测点自动报警时无需执行补录脚本。

1. **页面**（推荐，用户日常用法）：运维管理 → 异常事件提醒 → 「人工补录事件」。选设备/测点/参数、填超限数值与补录原因即可；来源固定记为「人工补录」，列表有「来源」列区分，详情里能看到补录人与原因。
2. **脚本**（批量造演示数据或没开前端时）：`Add-AlertEvent.ps1`。

```powershell
# 补一条 97.2℃ 的进行中事件，报警阈值 95℃（默认记为「人工补录」）
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\Add-AlertEvent.ps1 -SensorCode TEMP-003 -Value 97.2 -AlarmUpper 95 -NormalUpper 80

# 只看将要执行的 SQL，不写库
.\scripts\Add-AlertEvent.ps1 -SensorCode TEMP-003 -Value 97.2 -AlarmUpper 95 -DryRun

# 该参数已有一条未结束事件时，先按"自动恢复"结束旧的再写新的
.\scripts\Add-AlertEvent.ps1 -SensorCode TEMP-001 -Value 99.1 -EndPrevious

# 直接写入标为 REALTIME 的联调事件，跳过读数采集和阈值判定
.\scripts\Add-AlertEvent.ps1 -SensorCode TEMP-002 -Value 98.6 -Source REALTIME
```

接口层面：`POST /api/v1/alert-events`（S1-A05）。同一参数同时只能有一条未结束事件，重复补录返回 409 `EVENT_ALREADY_ACTIVE`；参数从未配过规则时，会按参数定义里的阈值补一条第 1 版规则（事件表的 `rule_version_id` 是非空外键）。

## 重建库后补齐设备建档记录

`database/dev/002_demo_metadata_seed.sql` 是直接 `INSERT` 8 台设备的，不经过 `POST /equipment`（S1-E03），所以**新库的 `p2_change_log` 里只有更正、没有「新增」**，设备详情的变更记录时间线缺起点，「首次新增纳入变更历史」这条就退化回未完成。

`Initialize-Database.ps1` 只导入 seed，不会自动补这一步。新建或重建库、且需要演示变更记录时，在 seed 完成后手工执行一次：

```powershell
python .\scripts\backfill_equipment_create_log.py           # 预览，不写库
python .\scripts\backfill_equipment_create_log.py --apply    # 写入 8 条 CREATE
python .\scripts\backfill_equipment_create_log.py --revert    # 按 request_id 前缀撤回
```

规则与依据见[数据来源说明](../docs/数据来源说明.md)「2026-11-16 补齐建档记录」。要点：`recorded_at` 取 `dim_equipment.created_time`（排在所有更正之前）、`after_value` 取该设备第一条更正的前置快照（即建档时档案全空，不重新构造）、`operator_name` 记「系统初始化」而不写人名、`reason` 统一为「设备档案随一期设备台账导入建立」、`request_id` 为 `backfill-create-<id>`（这批记录后补的唯一技术标识，也是 `--revert` 的删除依据）。只补不改，不动既有记录。

## 验收脚本的数据库连接

会连库的脚本（`verify_sensor_config.py`、`verify_sensor_delete.py`、`ui-check-parameter-edit.mjs`、`ui-check-sensor-delete.mjs`、`seed_demo_readings.py`、`backfill_equipment_create_log.py`）共用 `db_env.py` / `db-env.mjs` 解析连接信息，并在造测试数据之前先探一次库。

- 端口优先级：环境变量 `DB_PORT` > 仓库根 `.env` > 内置默认值 3306（仅历史兼容，不要依赖）。
- 每次运行会打印实际端口与来源，例如 `[DB] 127.0.0.1:3308 连接正常（端口来源：.env 文件）`。
- 连不上时立刻退出并说明端口来自哪里，不会留下半截验收数据；按提示改 `.env` 或 `export DB_PORT=<端口>` 后重跑即可。
- 本机 3306 可能被其他 MySQL 实例占用且账号不同，看到 `Access denied` 先确认 `.env` 的 `DB_PORT` 是否为运行中实例的端口。
