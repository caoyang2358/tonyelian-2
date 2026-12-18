"""Remove only attachments created by verify-attachment-formats.mjs, using its saved manifest.

Defaults to preview; --apply removes the labeled test rows and their stored file contents.
"""
import argparse
import json
from pathlib import Path
import re
import subprocess

from db_env import ROOT, load_config, mysql_command, preflight

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--apply', action='store_true')
args = parser.parse_args()
manifest_path = ROOT / '.local/verify/attachment-formats/report.json'
manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
operator = manifest['operator']
assert re.fullmatch(r'附件格式验收-[0-9a-f-]{36}', operator), 'Unexpected test operator'
ids = sorted({str(value) for value in manifest['attachmentIds']})
assert ids and all(re.fullmatch(r'[1-9][0-9]*', value) for value in ids)
request_ids = manifest['requestIds']
assert all(re.fullmatch(r'[0-9a-f-]{36}', value) for value in request_ids)
config = load_config()
assert config['host'] == '127.0.0.1' and config['name'] == 'copper_phase2_dev'
preflight(config)

def query(sql):
    result = subprocess.run(mysql_command(config, sql, tuple_only=True), capture_output=True,
                            text=True, encoding='utf-8', errors='replace')
    if result.returncode:
        raise RuntimeError('Test cleanup SQL failed; test data preserved. ' + result.stderr)
    return result.stdout.strip()

discovered = query(f"""SELECT c.object_id, c.request_id FROM p2_change_log c
    JOIN p2_attachment a ON c.object_type='ATTACHMENT' AND c.object_id=CAST(a.attachment_id AS CHAR)
    WHERE c.operator_name='{operator}' AND a.original_name LIKE '格式验收-%';""")
for line in discovered.splitlines():
    attachment_id, request_id = line.split('\t')
    assert re.fullmatch(r'[1-9][0-9]*', attachment_id)
    assert re.fullmatch(r'[0-9a-f-]{36}', request_id)
    ids.append(attachment_id)
    request_ids.append(request_id)
ids = sorted(set(ids))
request_ids = sorted(set(request_ids))
id_sql = ','.join(ids)
request_sql = ','.join("'" + value + "'" for value in request_ids)
rows = query(f"""SELECT a.attachment_id, a.storage_key FROM p2_attachment a
    JOIN p2_change_log c ON c.object_type='ATTACHMENT' AND c.object_id=CAST(a.attachment_id AS CHAR)
    AND c.action='CREATE' AND c.operator_name='{operator}' AND c.request_id IN ({request_sql})
    WHERE a.attachment_id IN ({id_sql}) AND a.original_name LIKE '格式验收-%';""")
files = [line.split('\t') for line in rows.splitlines()] if rows else []
assert {value[0] for value in files} == set(ids), 'Test provenance mismatch; nothing removed'
storage_root = (ROOT / 'backend/.local/attachments').resolve()
paths = []
for _, key in files:
    assert re.fullmatch(r'\d{4}/\d{2}/[0-9a-f-]{36}', key)
    target = (storage_root / key).resolve()
    assert target.is_relative_to(storage_root), 'Storage path escaped test root'
    paths.append(target)
print(f'Confirmed {len(ids)} labeled test attachments and {len(request_ids)} request results.')
if args.apply:
    query(f"""START TRANSACTION;
        DELETE FROM p2_attachment WHERE attachment_id IN ({id_sql}) AND original_name LIKE '格式验收-%';
        DELETE FROM p2_change_log WHERE operator_name='{operator}' AND object_type='ATTACHMENT'
            AND object_id IN ({id_sql}) AND request_id IN ({request_sql});
        DELETE FROM p2_request_result WHERE request_id IN ({request_sql})
            AND (operation='ATTACHMENT_UPLOAD' OR operation LIKE 'ATTACHMENT_REPLACE:%');
        COMMIT;""")
    assert query(f'SELECT COUNT(*) FROM p2_attachment WHERE attachment_id IN ({id_sql});') == '0'
    for target in paths:
        target.unlink(missing_ok=True)
    manifest['cleanedUp'] = True
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Removed only this verification run’s attachments, logs, request results and files.')
