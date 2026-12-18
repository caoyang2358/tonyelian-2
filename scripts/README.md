# 统一脚本

## 附件格式验收

本地服务启动后运行 `node scripts/verify-attachment-formats.mjs`（需可用的 Playwright；可通过 `PLAYWRIGHT_MODULE` 指定其 `index.mjs` 路径，通过 `CHROME_PATH` 指定 Chrome）。脚本使用 `scripts/fixtures/attachments` 内的真实格式样本，逐一验证维保合同、设备配图、设备手册、文档资料的页面上传、替换和下载字节一致性，并验证 MIME 别名、空文件、超限及不支持格式。

报告与截图保存在 `.local/verify/attachment-formats/`。验收会创建带唯一操作人标识的测试附件，完成后运行 `python scripts/cleanup_attachment_format_verification.py --apply` 清理本次测试记录与文件；不加 `--apply` 只预览。清理会核对报告、操作人、请求编号及附件归属，仅适用于本机 `copper_phase2_dev`。请先完成清理再再次运行验收，避免覆盖上一轮报告。

## 启动与通用脚本

测点与参数层级、独立参数删除验收：`node scripts/verify-sensor-parameter-hierarchy.mjs` 使用 `PLAYWRIGHT_MODULE` 和 `CHROME_PATH` 指定本机浏览器依赖，检查桌面/窄屏操作归属、取消与焦点返回、真实删除、规则多版本清理、幂等、原始历史及软删除历史保护、监测快照与事件保护、停用引导、并发版本冲突。仅使用临时设备与测点，结束后清理测试业务数据并保留审计。报告位于 `.local/verify/sensor-parameter-hierarchy/`。新后端在临时端口时可设 `SENSOR_HIERARCHY_API_BASE=http://127.0.0.1:18281/api/v1`，页面 API 同步转发到该端口。

能源演示数据：托管 `Start-Dev.ps1` 自动执行 `database/dev/003_demo_energy_meters.sql`，为两个演示车间补齐电、水、煤气总表；后端从 **2026-01-01 00:00** 连续生成到当前整点的模拟累计表码，走现有读数差统计。没有产出的日子用量为 0，2025-12-31 仍可提示缺读数，缺价提醒保留。元数据和读数同步均可重复执行，不新增价格或生产记录，不覆盖真实/手工读数。`-ExternalDatabase` 不灌入演示元数据且关闭模拟。详细手动启用方式见根 README。

只读验收：`powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\Test-Demo-Energy.ps1`，核对元旦已有读数、2026-10-10 三类能源为零、2025-12-31 仍缺读数。默认适用于未在 10 月 10 日补录产量的演示库；若该日已有生产，可用 `-NonProductionDate yyyy-MM-dd` 选择其他停产日。

参数与告警规则独立维护验收：`node scripts/verify-parameter-edit-dialog.mjs` 使用同上的 Playwright 配置和本机开发库，验证基础表单不再混入告警项、未配规则时可修改基本信息、独立规则启停及版本、即时告警、持续异常到时后触发与恢复、精度和历史范围保留、窄屏操作入口。临时档案经 API 清理；脚本产生的测试事件仅在核对临时测点身份后定向清除，报告位于 `.local/verify/parameter-edit-dialog/`。

新增测点与参数文案验收：`node scripts/verify-sensor-form-copy.mjs` 使用同上的 Playwright 配置，以临时设备/测点验证桌面与窄屏文案、真实新增、编码唯一性、可空采样周期、无工序归属字段、未配规则及停用判定，结束后经 API 清理临时档案，审计保留。报告与截图位于 `.local/verify/sensor-form-copy/`。只验收表单与新增接口时可设 `SENSOR_FORM_UI_ONLY=true`；报告会明确记录跳过了启停用的运行时验收。

设备管理自动刷新：`node scripts/verify-equipment-auto-refresh-ui.mjs` 使用同上的 Playwright 配置，以 GET 响应模拟外部更改，验证所有页签与统计的后台更新、删除条件自动变化、读取失败/超时自动恢复、慢请求合并、后台暂停及编辑草稿/筛选/分页保留。脚本拦截并拒绝所有写请求，不修改真实设备；报告与截图位于 `.local/verify/equipment-auto-refresh/`。删除弹窗及设备列表的手动刷新入口已移除，页面每 10 秒自动同步，本页操作成功立即同步。

设备删除限制与清理闭环：`python scripts/verify_equipment_deletion_flow.py` 核对真实数据库外键覆盖，并用临时设备验证十类阻塞、各类关联处理、多版测点规则清理、抄表历史保护和最终设备删除。`node scripts/verify-equipment-deletion-ui.mjs` 验证页面即时复查、关联入口、失败禁用、并发新增关联拦截及最终删除，Playwright 配置同上。报告与截图位于 `.local/verify/equipment-deletion/`，临时设备与现有设备隔离，测试审计保留。界面验收中的供应商与合同在解绑后按业务规则继续保留，完成验收可用 `python scripts/cleanup_equipment_deletion_fixtures.py --apply` 仅清理这些有创建留痕、名称匹配且无设备关联的临时档案；不加 `--apply` 仅预览。

设备附件删除验收：`python scripts/verify_attachment_delete.py` 在本机 `copper_phase2_dev` 创建临时配图、手册和文档，验证真实删除、磁盘清理、404、幂等、版本校验、知识关联及正文引用保护；测试数据自动清理。`node scripts/verify-attachment-delete-ui.mjs` 使用同上的 Playwright 配置，创建一个临时图片并通过页面确认删除，验证取消、窄屏、重复点击、失败提示及列表刷新。报告和截图保存于 `.local/verify/attachment-delete/`，界面测试保留其操作审计记录。

供应商解除关联及合同移出设备的弹窗验收：运行 `node scripts/verify-relationship-dialogs.mjs`，Playwright 与 Chrome 路径配置同上。脚本拦截写入请求，验证桌面/窄屏布局、取消与 Esc、焦点管理、失败重试、处理状态、防重复提交及保留其他设备关联，**不修改真实关联**。截图及报告位于 `.local/verify/relationship-dialogs/`。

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
