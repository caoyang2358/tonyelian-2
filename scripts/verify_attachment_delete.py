"""Verify device attachment deletion on the local dev database; uses only disposable fixtures."""
import json
from pathlib import Path
import re
import subprocess
import uuid
from db_env import ROOT, load_config, preflight, mysql_command
from verify_attachment import call, upload, send

config = load_config()
assert config['host'] == '127.0.0.1' and config['name'] == 'copper_phase2_dev'
preflight(config)
operator = '附件删除验收-' + str(uuid.uuid4())
attachments = []
article_id = None
checks = []
request_ids = []
report = {'operator': operator, 'checks': checks}
out = ROOT / '.local/verify/attachment-delete'
out.mkdir(parents=True, exist_ok=True)

def sql(statement):
    result = subprocess.run(mysql_command(config, statement, tuple_only=True), capture_output=True,
                            text=True, encoding='utf-8', errors='replace')
    if result.returncode: raise RuntimeError('Verification SQL failed: ' + result.stderr)
    return result.stdout.strip()

def request_id():
    value = str(uuid.uuid4())
    request_ids.append(value)
    return value

def check(label, condition):
    assert condition, label
    checks.append(label)
    print('PASS ' + label)

def delete(item, **overrides):
    body = {'requestId': request_id(), 'operatorName': operator, 'expectedVersion': item['version'],
            'reason': '删除验收临时文件', 'confirmed': True, **overrides}
    status, payload = call('DELETE', 'http://127.0.0.1:5174/api/v1/attachments/' + item['attachmentId'], body)
    return status, payload, body

try:
    status, data = call('GET', 'http://127.0.0.1:5174/api/v1/equipment?pageSize=100')
    assert status == 200
    equipment = data['data']['items'][0]
    for kind, ext, media_type in [('IMAGE', 'png', 'image/png'), ('MANUAL', 'pdf', 'application/pdf'),
                                   ('DOCUMENT', 'docx', 'application/vnd.openxmlformats-officedocument.wordprocessingml.document')]:
        content = (ROOT / f'scripts/fixtures/attachments/sample.{ext}').read_bytes()
        status, payload = upload('EQUIPMENT', equipment['id'], kind, f'删除验收-{kind}.{ext}', media_type,
                                 content, request_id=request_id(), operator=operator)
        assert status == 200, payload
        item = payload['data']; attachments.append(item['attachmentId'])
        file_key = sql(f"SELECT storage_key FROM p2_attachment WHERE attachment_id={int(item['attachmentId'])};")
        path = (ROOT / 'backend/.local/attachments' / file_key).resolve()
        assert path.is_relative_to((ROOT / 'backend/.local/attachments').resolve())
        check(kind + ': 上传后磁盘文件存在', path.is_file())
        status, _, _ = delete(item, confirmed=False)
        check(kind + ': 未确认请求被拒绝', status == 400 and path.is_file())
        status, _, _ = delete(item, expectedVersion=item['version'] + 1)
        check(kind + ': 旧/错误版本被拒绝', status == 409 and path.is_file())

        if kind == 'MANUAL':
            article_id = sql(f"""INSERT INTO p2_knowledge_article(title,category,equipment_id,content,steps,created_at,updated_at)
                VALUES('{operator}','INTRODUCTION',{int(equipment['id'])},'删除保护测试',JSON_ARRAY(),NOW(3),NOW(3));
                SELECT LAST_INSERT_ID();""")
            assert re.fullmatch(r'[1-9][0-9]*', article_id)
            sql(f'INSERT INTO p2_knowledge_attachment(article_id,attachment_id,display_order) VALUES({article_id},{int(item["attachmentId"])},0);')
            status, rejected, _ = delete(item)
            check('知识引用阻止删除', status == 409 and rejected['code'] == 'RELATED_DATA_EXISTS' and path.is_file())
            check('被引用文件仍可下载', send('GET', f'http://127.0.0.1:5174/api/v1/attachments/{item["attachmentId"]}/content')[2] == content)
            sql(f'DELETE FROM p2_knowledge_attachment WHERE article_id={article_id};')
            sql(f"UPDATE p2_knowledge_article SET content='<img src=\"/api/v1/attachments/{item['attachmentId']}/content\">' WHERE article_id={article_id};")
            status, rejected, _ = delete(item)
            check('知识正文引用也阻止删除', status == 409 and rejected['code'] == 'RELATED_DATA_EXISTS' and path.is_file())
            sql(f'DELETE FROM p2_knowledge_article WHERE article_id={article_id};'); article_id = None

        status, payload, body = delete(item)
        if status != 200: print('DELETE RESPONSE', status, json.dumps(payload, ensure_ascii=False))
        check(kind + ': 确认删除成功', status == 200 and payload['data'] == {'attachmentId': item['attachmentId'], 'deleted': True})
        check(kind + ': 提交后文件已清理', not path.exists())
        for suffix in ['', '/content', '/content?download=true']:
            status, _, _ = send('GET', f'http://127.0.0.1:5174/api/v1/attachments/{item["attachmentId"]}' + suffix)
            check(kind + ': 删除后 404 ' + suffix, status == 404)
        status, replay = call('DELETE', f'http://127.0.0.1:5174/api/v1/attachments/{item["attachmentId"]}', body)
        check(kind + ': 原请求幂等重试成功', status == 200 and replay['data'] == payload['data'])
        status, conflict = call('DELETE', f'http://127.0.0.1:5174/api/v1/attachments/{item["attachmentId"]}', {**body, 'reason': '不同内容'})
        check(kind + ': 同号不同请求被拒绝', status == 409 and conflict['code'] == 'IDEMPOTENCY_CONFLICT')
        audit = sql(f"SELECT COUNT(*) FROM p2_change_log WHERE object_type='ATTACHMENT' AND object_id='{int(item['attachmentId'])}' AND action='DELETE' AND operator_name='{operator}';")
        check(kind + ': 删除审计只记录一次', audit == '1')
    report['passed'] = True
finally:
    # Cleanup only the disposable verification fixtures and their audit/idempotency records.
    if article_id:
        sql(f'DELETE FROM p2_knowledge_attachment WHERE article_id={article_id}; DELETE FROM p2_knowledge_article WHERE article_id={article_id};')
    for attachment_id in attachments:
        if sql(f'SELECT COUNT(*) FROM p2_attachment WHERE attachment_id={int(attachment_id)};') != '0':
            status, item = call('GET', f'http://127.0.0.1:5174/api/v1/attachments/{attachment_id}')
            if status == 200:
                cleanup_status, cleanup_payload, _ = delete(item['data'])
                assert cleanup_status == 200, ('Temporary file cleanup incomplete', attachment_id, cleanup_payload)
    sql(f"DELETE FROM p2_change_log WHERE operator_name='{operator}' AND object_type='ATTACHMENT';")
    if request_ids:
        values = ','.join("'" + value + "'" for value in request_ids)
        sql(f'DELETE FROM p2_request_result WHERE request_id IN ({values});')
    report['cleanedUp'] = True
    (out / 'api-report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
    print(f'{len(checks)} checks completed; disposable fixtures cleaned up.')
