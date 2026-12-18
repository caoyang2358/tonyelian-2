"""Local dev audit of all equipment blockers and the clear-relations -> delete workflow.

Creates one disposable equipment aggregate; existing equipment and business history are never edited.
"""
import json
import subprocess
import uuid
from db_env import ROOT, load_config, preflight, mysql_command
from verify_attachment import call, upload
from verify_equipment_delete import profile_body

BASE = 'http://127.0.0.1:5174/api/v1'
config = load_config()
assert config['host'] == '127.0.0.1' and config['name'] == 'copper_phase2_dev'
preflight(config)
tag = uuid.uuid4().hex[:12]
operator = '设备删除链路验收-' + tag
checks = []
ids = {}
requests = []
out = ROOT / '.local/verify/equipment-deletion'
out.mkdir(parents=True, exist_ok=True)

def sql(statement):
    result = subprocess.run(mysql_command(config, statement, tuple_only=True), capture_output=True,
                            text=True, encoding='utf-8', errors='replace')
    if result.returncode: raise RuntimeError(result.stderr)
    return result.stdout.strip()

def meta(**extra):
    request_id = str(uuid.uuid4()); requests.append(request_id)
    return {'requestId': request_id, 'operatorName': operator, **extra}

def api(method, path, body=None):
    status, result = call(method, BASE + path, body)
    assert status == 200, (method, path, status, result)
    return result['data']

def check(label, condition):
    assert condition, label
    checks.append(label); print('PASS ' + label)

def detail(): return api('GET', '/equipment/' + ids['equipment'])

def assert_blocked(kind):
    current = detail()
    check(kind + ': 返回具体阻塞项与处理方法', not current['deletion']['allowed'] and
          any(b['type'] == kind and b['count'] > 0 and len(b['message']) > 30 for b in current['deletion']['blockers']))
    status, result = call('DELETE', BASE + '/equipment/' + ids['equipment'],
                          meta(expectedVersion=current['version'], reason='临时验收设备删除', confirmed=True))
    check(kind + ': 服务端拦截绕过前端的删除', status == 409 and result['code'] == 'RELATED_DATA_EXISTS')

def assert_cleared(kind):
    check(kind + ': 解除后阻塞项消失', all(b['type'] != kind for b in detail()['deletion']['blockers']))

report = {'operator': operator, 'checks': checks}
try:
    expected_tables = {'dim_sensor', 'ads_parameter_monitor', 'p2_alert_event', 'p2_inspection',
        'p2_repair_order', 'p2_contract_equipment', 'p2_knowledge_article', 'p2_network_node',
        'p2_attachment', 'p2_equipment_supplier', 'p2_equipment_profile'}
    actual = set(sql("SELECT DISTINCT TABLE_NAME FROM information_schema.KEY_COLUMN_USAGE WHERE REFERENCED_TABLE_SCHEMA=DATABASE() AND REFERENCED_TABLE_NAME='dim_equipment';").splitlines())
    check('当前数据库的设备外键均被覆盖', actual == expected_tables)
    body = profile_body('FLOW-' + tag, str(uuid.uuid4()), operator)
    requests.append(body['requestId'])
    equipment = api('POST', '/equipment', body)
    eq = ids['equipment'] = equipment['id']
    check('纯档案设备允许删除，新增审计不构成阻塞', detail()['deletion']['allowed'])
    sensor = api('POST', '/sensors', meta(reason='设备删除链路验收', sensorCode='FLOW-' + tag,
        name='删除链路临时测点', equipmentId=eq, sensorType='温度', location='临时验收', purpose=None, enabled=True))
    sensor_id = ids['sensor'] = sensor['sensorId']
    assert_blocked('SENSOR')
    parameter = api('POST', f'/sensors/{sensor_id}/parameters', meta(reason=None, parameterCode='TEMP',
        name='验收参数', dataType='DECIMAL', unitCode='Pa', decimalPlaces=2, samplingIntervalSeconds=60,
        enabled=True, rule={'normalLower': '0.5', 'normalUpper': '1.5',
          'alarmLower': '0.1', 'alarmUpper': '2.0', 'unitCode': 'Pa', 'triggerMode': 'IMMEDIATE',
          'durationSeconds': None, 'enabled': True}))
    pid = ids['parameter'] = parameter['parameterId']
    rid = sql(f'SELECT MAX(rule_version_id) FROM p2_alert_rule_version WHERE parameter_id={int(pid)};')
    sql(f"""INSERT INTO p2_alert_rule_version(parameter_id,rule_version,previous_rule_version_id,enabled,effective_at,operator_name,reason)
        VALUES({int(pid)},2,{int(rid)},1,NOW(3),'{operator}','验收阈值变更');""")

    supplier = api('POST', '/suppliers', meta(name=operator, contactName=None, phone=None, remark='临时验收', equipmentIds=[eq]))
    ids['supplier'] = supplier['supplierId']; assert_blocked('SUPPLIER')
    api('PUT', '/suppliers/' + ids['supplier'], meta(expectedVersion=supplier['version'], reason='验收解绑',
        name=supplier['name'], contactName=None, phone=None, remark='临时验收', equipmentIds=[]))
    assert_cleared('SUPPLIER')
    check('解除关联后供应商资料保留', api('GET', '/suppliers/' + ids['supplier'])['equipmentIds'] == [])

    contract = api('POST', '/maintenance-contracts', meta(serviceOrganization=operator, contractNumber='FLOW-' + tag,
        startDate=None, endDate=None, remark='临时验收', equipmentIds=[eq]))
    ids['contract'] = contract['contractId']; assert_blocked('CONTRACT')
    api('PUT', '/maintenance-contracts/' + ids['contract'], meta(expectedVersion=contract['version'], reason='验收移出设备',
        serviceOrganization=operator, contractNumber='FLOW-' + tag, startDate=None, endDate=None,
        remark='临时验收', equipmentIds=[]))
    assert_cleared('CONTRACT')
    check('移出设备后合同资料保留', api('GET', '/maintenance-contracts/' + ids['contract'])['equipmentIds'] == [])

    request = meta(); status, attachment = upload('EQUIPMENT', eq, 'IMAGE', '设备删除链路验收.png', 'image/png',
        (ROOT / 'scripts/fixtures/attachments/sample.png').read_bytes(), request_id=request['requestId'], operator=operator)
    assert status == 200, attachment
    ids['attachment'] = attachment['data']['attachmentId']; assert_blocked('ATTACHMENT')
    api('DELETE', '/attachments/' + ids['attachment'], meta(expectedVersion=attachment['data']['version'], reason='验收清理附件', confirmed=True))
    assert_cleared('ATTACHMENT')

    aid = ids['article'] = sql(f"""INSERT INTO p2_knowledge_article(title,category,equipment_id,content,steps,created_at,updated_at)
        VALUES('{operator}','INTRODUCTION',{int(eq)},'设备删除范围验收',JSON_ARRAY(),NOW(3),NOW(3)); SELECT LAST_INSERT_ID();""")
    assert_blocked('KNOWLEDGE')
    sql(f"UPDATE p2_knowledge_article SET equipment_id=NULL,equipment_type='OTHER' WHERE article_id={int(aid)};")
    assert_cleared('KNOWLEDGE')
    check('解除指定设备后知识内容保留', sql(f'SELECT COUNT(*) FROM p2_knowledge_article WHERE article_id={int(aid)};') == '1')

    # Temporary histories exist only on the disposable device; real records are never cleaned.
    inspection = sql(f"""INSERT INTO p2_inspection(equipment_id,inspected_at,inspector_name,content,result,operator_name,recorded_at,updated_at)
        VALUES({int(eq)},NOW(3),'{operator}','临时验收','NORMAL','{operator}',NOW(3),NOW(3)); SELECT LAST_INSERT_ID();""")
    assert_blocked('INSPECTION')
    check('被拦截后巡检历史未被级联删除', sql(f'SELECT COUNT(*) FROM p2_inspection WHERE inspection_id={int(inspection)};') == '1')
    sql(f'DELETE FROM p2_inspection WHERE equipment_id={int(eq)};'); assert_cleared('INSPECTION')
    sql(f"""INSERT INTO p2_repair_order(order_no,equipment_id,source_type,status,description,created_at,updated_at)
        VALUES('FLOW-{tag}',{int(eq)},'MANUAL','DRAFT','临时验收',NOW(3),NOW(3));""")
    assert_blocked('REPAIR')
    sql(f'DELETE FROM p2_repair_order WHERE equipment_id={int(eq)};'); assert_cleared('REPAIR')
    sql(f"""INSERT INTO p2_alert_event(equipment_id,sensor_id,parameter_id,rule_version_id,started_at,triggered_at,updated_at)
        VALUES({int(eq)},{int(sensor_id)},{int(pid)},{int(rid)},NOW(3),NOW(3),NOW(3));""")
    assert_blocked('ALERT_EVENT')
    sensor_detail = api('GET', '/sensors/' + sensor_id)
    check('规则被事件引用时仍阻止测点删除', any(b['type'] == 'ALERT_EVENT' for b in sensor_detail['deletion']['blockers']))
    sql(f'DELETE FROM p2_alert_event WHERE equipment_id={int(eq)};'); assert_cleared('ALERT_EVENT')
    sql(f"""INSERT INTO ads_parameter_monitor(sensor_id,parameter_id,workshop_id,equipment_id,quality_status,limit_status,latest_collect_time,refresh_time)
        VALUES({int(sensor_id)},{int(pid)},1,{int(eq)},'GOOD','NORMAL',NOW(),NOW());""")
    assert_blocked('MONITOR')
    sql(f'DELETE FROM ads_parameter_monitor WHERE equipment_id={int(eq)};'); assert_cleared('MONITOR')
    sql(f"INSERT INTO p2_meter_reading(sensor_id,reading_at,cumulative_value,reading_source,note) VALUES({int(sensor_id)},NOW(3),10,'MANUAL','临时验收');")
    check('表计累计读数会阻止测点删除', any(b['type'] == 'ENERGY' for b in api('GET', '/sensors/' + sensor_id)['deletion']['blockers']))
    sql(f'DELETE FROM p2_meter_reading WHERE sensor_id={int(sensor_id)};')

    if sql('SELECT COUNT(*) FROM p2_network_layout WHERE workshop_id=1;') == '0':
        sql('INSERT INTO p2_network_layout(workshop_id,version,updated_at) VALUES(1,1,NOW(3));')
        ids['createdLayout'] = True
    ne, ns, edge = 'flow-e-' + tag, 'flow-s-' + tag, 'flow-edge-' + tag
    sql(f"""INSERT INTO p2_network_node(workshop_id,node_id,equipment_id,x_percent,y_percent) VALUES(1,'{ne}',{int(eq)},10,10);
        INSERT INTO p2_network_node(workshop_id,node_id,sensor_id,x_percent,y_percent) VALUES(1,'{ns}',{int(sensor_id)},20,20);
        INSERT INTO p2_network_edge(workshop_id,edge_id,from_node_id,to_node_id) VALUES(1,'{edge}','{ne}','{ns}');""")
    assert_blocked('LAYOUT')
    sensor_detail = api('GET', '/sensors/' + sensor_id)
    check('只有规则配置和组网节点的测点允许删除', sensor_detail['deletion']['allowed'])
    api('DELETE', '/sensors/' + sensor_id, meta(expectedVersion=sensor_detail['version'], reason='无业务历史，验收删除', confirmed=True))
    check('多版规则按依赖顺序清理', sql(f'SELECT COUNT(*) FROM p2_alert_rule_version WHERE parameter_id={int(pid)};') == '0')
    check('测点节点及其连线一起清理', sql(f"SELECT COUNT(*) FROM p2_network_node WHERE sensor_id={int(sensor_id)};") == '0'
          and sql(f"SELECT COUNT(*) FROM p2_network_edge WHERE edge_id='{edge}';") == '0')
    audit = sql(f"SELECT before_value FROM p2_change_log WHERE object_type='SENSOR' AND object_id='{int(sensor_id)}' AND action='DELETE';")
    check('删除留痕保留完整规则历史', len(json.loads(audit)['ruleVersions']) == 2)
    assert_cleared('SENSOR')
    sql(f"DELETE FROM p2_network_node WHERE workshop_id=1 AND node_id='{ne}' AND equipment_id={int(eq)};")
    assert_cleared('LAYOUT')
    current = detail()
    check('全部可清理关联移除后，设备允许删除', current['deletion']['allowed'] and current['deletion']['blockers'] == [])
    receipt = api('DELETE', '/equipment/' + eq, meta(expectedVersion=current['version'], reason='完成删除闭环验收', confirmed=True))
    check('设备最终删除成功', receipt['deleted'])
    check('设备已从查询中移除', call('GET', BASE + '/equipment/' + eq)[0] == 404)
    report['passed'] = True
finally:
    report['fixtureIds'] = ids
    (out / 'api-report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
    # Independent fixture rows survive an unlink by design; remove only those created here.
    if 'article' in ids: sql(f'DELETE FROM p2_knowledge_article WHERE article_id={int(ids["article"])};')
    if 'supplier' in ids:
        sql(f'DELETE FROM p2_equipment_supplier WHERE supplier_id={int(ids["supplier"])}; DELETE FROM p2_supplier WHERE supplier_id={int(ids["supplier"])};')
    if 'contract' in ids:
        sql(f'DELETE FROM p2_contract_equipment WHERE contract_id={int(ids["contract"])}; DELETE FROM p2_maintenance_contract WHERE contract_id={int(ids["contract"])};')
    if ids.get('createdLayout'):
        sql('DELETE FROM p2_network_layout WHERE workshop_id=1 AND NOT EXISTS(SELECT 1 FROM p2_network_node WHERE workshop_id=1);')
    print(f'{len(checks)} workflow checks completed; report: {out / "api-report.json"}')
