import {useState} from 'react';
import {ApiError, api} from '../../lib/api';
import type {SensorParameterEditable, SensorRuleSnapshot} from '../../lib/api';
import {formatUnit} from '../../lib/reading';
import './equipment.css';

/** 只维护告警规则；基础配置原样提交，并用配置版本避免覆盖其他人的修改。 */
export function ParameterRuleDialog({parameter, sensorCode, onClose, onSaved}: {
  parameter: SensorParameterEditable;
  sensorCode: string;
  onClose: () => void;
  onSaved: (result: {effectNote: string; ruleVersionId: string | null}) => void;
}) {
  const existing = parameter.rule;
  const [lower, setLower] = useState(existing?.alarmLower ?? '');
  const [upper, setUpper] = useState(existing?.alarmUpper ?? '');
  const [mode, setMode] = useState(existing?.triggerMode === 'SUSTAINED' ? 'SUSTAINED' : 'IMMEDIATE');
  const [seconds, setSeconds] = useState(String(existing?.durationSeconds ?? 30));
  const [enabled, setEnabled] = useState(existing?.enabled ?? true);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const numeric = parameter.dataType === 'DECIMAL' || parameter.dataType === 'INTEGER';

  async function save() {
    if (enabled && !numeric) { setError('仅数值或整数参数支持阈值告警。'); return; }
    if (enabled && !lower.trim() && !upper.trim()) { setError('启用告警时，请至少填写一个报警限值。'); return; }
    for (const value of [lower, upper]) {
      if (value.trim() && !Number.isFinite(Number(value))) { setError('报警限值必须为有效数字。'); return; }
    }
    if (lower.trim() && upper.trim() && Number(lower) > Number(upper)) {
      setError('报警下限不得大于报警上限。'); return;
    }
    if (mode === 'SUSTAINED' && (!Number.isInteger(Number(seconds)) || Number(seconds) <= 0)) {
      setError('持续异常秒数必须为正整数。'); return;
    }
    const rule: SensorRuleSnapshot = {
      // 历史正常范围仍留在规则快照中，本入口只修改实际参与告警的字段。
      normalLower: existing?.normalLower ?? null, normalUpper: existing?.normalUpper ?? null,
      alarmLower: lower.trim() || null, alarmUpper: upper.trim() || null,
      unitCode: existing?.unitCode ?? parameter.unitCode,
      triggerMode: mode, durationSeconds: mode === 'SUSTAINED' ? Number(seconds) : null, enabled,
    };
    setSaving(true); setError(null);
    try {
      let operatorName = '设备管理员';
      try { operatorName = localStorage.getItem('eq-operator-name')?.trim() || operatorName; } catch { /* 使用默认操作人 */ }
      const result = await api.updateSensorParameter(parameter.parameterId, {
        name: parameter.name, unitCode: parameter.unitCode, decimalPlaces: parameter.decimalPlaces,
        samplingIntervalSeconds: parameter.samplingIntervalSeconds, enabled: parameter.enabled, rule,
      }, {requestId: crypto.randomUUID(), operatorName, expectedVersion: parameter.version});
      onSaved(result.data);
    } catch (failure) {
      if (failure instanceof ApiError) {
        const fields = Object.values(failure.fields);
        setError(fields.length ? `${failure.message}（${fields.join('；')}）` : failure.message);
      } else setError('保存失败，请稍后重试。');
    } finally { setSaving(false); }
  }

  return <div className="eq-overlay" role="presentation"
    onMouseDown={event => { if (event.target === event.currentTarget && !saving) onClose(); }}>
    <div className="eq-dialog-wrap eq-rule-dialog" role="dialog" aria-modal="true" aria-label="告警规则">
      <div className="eq-dialog-head">
        <h2>告警规则</h2>
        <p>所属测点：{sensorCode} · 参数：{parameter.parameterCode}（{parameter.name}）</p>
      </div>
      <div className="eq-dialog-body">
        <p className="eq-form-hint">{formatUnit(parameter.unitCode) ? `限值单位：${formatUnit(parameter.unitCode)}。` : '该参数未设置计量单位。'}读数低于下限或高于上限时判为异常，等于限值时不触发。</p>
        {!numeric && <p className="eq-form-hint">该参数为非数值类型，可停用已有规则；阈值告警仅适用于数值或整数参数。</p>}
        <div className="eq-form-row">
          <label className="eq-form-field"><span>报警下限</span>
            <input value={lower} onChange={event => { setLower(event.target.value); setError(null); }} disabled={!numeric}
              inputMode="decimal" placeholder="留空表示不设下限" />
          </label>
          <label className="eq-form-field"><span>报警上限</span>
            <input value={upper} onChange={event => { setUpper(event.target.value); setError(null); }} disabled={!numeric}
              inputMode="decimal" placeholder="留空表示不设上限" />
          </label>
        </div>
        <div className={mode === 'SUSTAINED' ? 'eq-form-row' : 'eq-form-row is-full'}>
          <label className="eq-form-field"><span>触发方式</span>
            <select value={mode} onChange={event => { setMode(event.target.value); setError(null); }} disabled={!numeric}>
              <option value="IMMEDIATE">立即触发</option>
              <option value="SUSTAINED">持续异常后触发</option>
            </select>
          </label>
          {mode === 'SUSTAINED' && <label className="eq-form-field"><span>持续异常秒数</span>
            <input type="number" min={1} step={1} value={seconds} disabled={!numeric}
              onChange={event => { setSeconds(event.target.value); setError(null); }} placeholder="如 30" />
          </label>}
        </div>
        {mode === 'SUSTAINED' && <p className="eq-form-hint">
          连续异常达到设定时长后，由后续有效读数触发。相邻读数间隔超过{parameter.samplingIntervalSeconds == null
            ? ' 60 秒（未设采样周期）' : ` ${parameter.samplingIntervalSeconds * 2} 秒（采样周期的两倍）`}视为采集中断；恢复正常或配置变化后重新计时。
        </p>}
        {(!parameter.enabled) && <p className="eq-form-hint">当前参数已停用，保存规则后仍暂停判断；启用参数后才参与后续判断。</p>}
        <label className="eq-sensor-switch">
          <input type="checkbox" checked={enabled} onChange={event => { setEnabled(event.target.checked); setError(null); }} />
          <span>启用告警（停用后不再判断，历史规则和事件保留）</span>
        </label>
        <p className="eq-form-hint">修改限值、触发方式或启停状态会生成新规则版本。</p>
        {error && <p className="eq-form-error" role="alert">{error}</p>}
      </div>
      <div className="eq-dialog-foot">
        <span className="eq-spacer" />
        <button type="button" className="button" disabled={saving} onClick={onClose}>取消</button>
        <button type="button" className="button is-primary" disabled={saving} onClick={() => void save()}>{saving ? '保存中…' : '保存规则'}</button>
      </div>
    </div>
  </div>;
}
