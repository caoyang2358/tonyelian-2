"""Preview (or --apply) cleanup of unbound supplier/contract fixtures from the UI deletion test.

Only exact test names backed by their CREATE audit are considered; existing business rows are excluded.
"""
import argparse
import json
import re
import subprocess
from db_env import ROOT, load_config, preflight, mysql_command

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--apply', action='store_true')
args = parser.parse_args()
config = load_config()
assert config['host'] == '127.0.0.1' and config['name'] == 'copper_phase2_dev'
preflight(config)

def sql(statement):
    result = subprocess.run(mysql_command(config, statement, tuple_only=True), capture_output=True,
                            text=True, encoding='utf-8', errors='replace')
    if result.returncode: raise RuntimeError(result.stderr)
    return result.stdout.strip()

for table, key, name, relation, object_type in [
    ('p2_supplier', 'supplier_id', 'name', 'p2_equipment_supplier', 'SUPPLIER'),
    ('p2_maintenance_contract', 'contract_id', 'service_organization', 'p2_contract_equipment', 'MAINTENANCE_CONTRACT')]:
    rows = sql(f"""SELECT t.{key},t.{name} FROM {table} t
        WHERE t.{name} LIKE '设备删除界面验收-%'
        AND NOT EXISTS(SELECT 1 FROM {relation} r WHERE r.{key}=t.{key})
        AND EXISTS(SELECT 1 FROM p2_change_log c WHERE c.object_type='{object_type}' AND c.action='CREATE'
          AND BINARY c.object_id=BINARY CAST(t.{key} AS CHAR) AND BINARY c.operator_name=BINARY t.{name});""")
    for line in rows.splitlines():
        item_id, operator = line.split('\t')
        assert re.fullmatch(r'[1-9][0-9]*', item_id)
        assert re.fullmatch(r'设备删除界面验收-[0-9a-f]{8}', operator)
        print(f'Confirmed disposable unbound fixture: {table} {item_id}')
        if args.apply:
            sql(f"DELETE FROM {table} WHERE {key}={int(item_id)} AND {name}='{operator}' AND NOT EXISTS(SELECT 1 FROM {relation} WHERE {key}={int(item_id)});")
if args.apply:
    report_path = ROOT / '.local/verify/equipment-deletion/ui-report.json'
    if report_path.exists():
        report = json.loads(report_path.read_text(encoding='utf-8'))
        report['independentFixturesCleaned'] = True
        report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
    print('Temporary supplier/contract fixtures cleaned; audit history preserved.')
