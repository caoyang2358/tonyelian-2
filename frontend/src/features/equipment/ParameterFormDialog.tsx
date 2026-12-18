import { useState } from 'react';
import { ApiError, api } from '../../lib/api';
import type { SensorParameterEditable } from '../../lib/api';
import {useEquipmentResource} from './useEquipmentResource';
import './equipment.css';

/** 参数基础信息；告警规则通过参数行的独立入口维护。 */

interface Draft {
  parameterCode: string;
  name: string;
  dataType: string;
  unitCode: string;
  decimalPlaces: string;
  samplingIntervalSeconds: string;
  enabled: boolean;
}

const DATA_TYPES = [
  {code: 'DECIMAL', label: '数值（DECIMAL）'},
  {code: 'INTEGER', label: '整数（INTEGER）'},
  {code: 'BOOLEAN', label: '布尔（BOOLEAN）'},
  {code: 'STRING', label: '文本（STRING）'},
];

const EMPTY: Draft = {
  parameterCode: '', name: '', dataType: 'DECIMAL', unitCode: '',
  decimalPlaces: '2', samplingIntervalSeconds: '', enabled: true,
};

const TYPE_LABELS = new Map(DATA_TYPES.map(item => [item.code, item.label]));

function fromParameter(parameter: SensorParameterEditable): Draft {
  return {
    parameterCode: parameter.parameterCode,
    name: parameter.name,
    dataType: parameter.dataType,
    unitCode: parameter.unitCode ?? '',
    decimalPlaces: parameter.dataType === 'DECIMAL' ? String(parameter.decimalPlaces) : '0',
    samplingIntervalSeconds: parameter.samplingIntervalSeconds == null
      ? '' : String(parameter.samplingIntervalSeconds),
    enabled: parameter.enabled,

  };
}

function newRequestId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') return crypto.randomUUID();
  return `${Date.now().toString(16)}-${Math.random().toString(16).slice(2, 10)}`;
}

function rememberedOperator(): string {
  try { return window.localStorage.getItem('eq-operator-name')?.trim() || '设备管理员'; }
  catch { return '设备管理员'; }
}

/** 空串按 null 送；后端要求可空字段也显式出现，所以不做字段省略。 */
function orNull(value: string): string | null {
  const trimmed = value.trim();
  return trimmed === '' ? null : trimmed;
}

export function ParameterFormDialog({sensorId, sensorCode, parameter, onClose, onSaved}: {
  sensorId: string;
  sensorCode: string;
  /** 传了就是修改（S1-P08），不传就是新增（S1-P07）。 */
  parameter?: SensorParameterEditable | null;
  onClose: () => void;
  /** result 是服务端给的生效说明：改没改规则、有没有结束事件，都由它说，不靠前端猜。 */
  onSaved: (result?: {effectNote: string; ruleVersionId: string | null}) => void;
}) {
  const editing = parameter != null;
  const [draft, setDraft] = useState<Draft>(() => (parameter ? fromParameter(parameter) : EMPTY));
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const {data: reference, error: refError} = useEquipmentResource(['equipment-parameter-options'],
    async signal => (await api.referenceData(signal)).data);
  const units = reference?.units ?? [];

  function validate(): string | null {
    if (!editing) {
      const code = draft.parameterCode.trim();
      if (!code) return '请填写参数编码。';
      if (!/^[A-Za-z0-9][A-Za-z0-9._-]*$/.test(code)) {
        return '参数编码只能包含字母、数字、点、横线与下划线，且以字母或数字开头。';
      }
    }
    if (!draft.name.trim()) return '请填写参数名称。';
    if (draft.dataType === 'DECIMAL' && draft.decimalPlaces.trim() !== '') {
      const places = Number(draft.decimalPlaces);
      if (!Number.isInteger(places) || places < 0 || places > 10) return '小数位必须是 0 到 10 之间的整数。';
    }
    if (draft.samplingIntervalSeconds.trim() !== '') {
      const seconds = Number(draft.samplingIntervalSeconds);
      if (!Number.isInteger(seconds) || seconds <= 0) return '采样周期必须是正整数秒，或留空表示不设固定周期。';
    }

    return null;
  }

  async function submit() {
    const invalid = validate();
    if (invalid) { setError(invalid); return; }

    setSaving(true);
    setError(null);
    try {
      const decimalPlaces = draft.dataType !== 'DECIMAL' ? 0
        : draft.decimalPlaces.trim() === '' ? null : Number(draft.decimalPlaces);
      const samplingIntervalSeconds = draft.samplingIntervalSeconds.trim() === ''
        ? null : Number(draft.samplingIntervalSeconds);
      const unitCode = orNull(draft.unitCode);

      if (editing && parameter) {
        const result = await api.updateSensorParameter(parameter.parameterId, {
          name: draft.name.trim(), unitCode, decimalPlaces, samplingIntervalSeconds,
          enabled: draft.enabled, rule: null,
        }, {
          requestId: newRequestId(), operatorName: rememberedOperator(),
          expectedVersion: parameter.version,
        });
        onSaved({effectNote: result.data.effectNote, ruleVersionId: result.data.ruleVersionId});
        return;
      }

      await api.createSensorParameter(sensorId, {
        parameterCode: draft.parameterCode.trim(),
        name: draft.name.trim(),
        dataType: draft.dataType,
        unitCode, decimalPlaces, samplingIntervalSeconds,
        enabled: draft.enabled,
        rule: null,
      }, {requestId: newRequestId(), operatorName: rememberedOperator()});
      onSaved();
    } catch (failure: unknown) {
      // 后端的 400 是字段级的，直接把字段说明带出来；只显示"校验未通过"等于让人盲改。
      if (failure instanceof ApiError) {
        const detail = Object.values(failure.fields);
        setError(detail.length > 0 ? `${failure.message}（${detail.join('；')}）` : failure.message);
      } else {
        setError('保存失败，请稍后重试。');
      }
    } finally {
      setSaving(false);
    }
  }

  const update = (patch: Partial<Draft>) => setDraft(previous => ({...previous, ...patch,
    ...(patch.dataType && patch.dataType !== previous.dataType
      ? {decimalPlaces: patch.dataType === 'DECIMAL' ? '2' : '0'} : {}),
  }));

  return <div className="eq-overlay" role="presentation"
              onMouseDown={event => { if (event.target === event.currentTarget && !saving) onClose(); }}>
    <div className="eq-dialog-wrap" role="dialog" aria-modal="true"
         aria-label={editing ? '修改参数' : '新增参数'}>
      <div className="eq-dialog-head">
        <h2>{editing ? '修改参数' : '新增参数'}</h2>
        <p>{editing
          ? `测点 ${sensorCode} · 参数 ${parameter.parameterCode} · 当前配置版本 v${parameter.version}`
          : `所属测点：${sensorCode} · 保存后可被采集映射引用`}</p>
      </div>

      <div className="eq-dialog-body">
        <div className="eq-form-row">
          <label className="eq-form-field">
            <span>参数编码{editing ? '' : <em>*</em>}</span>
            <input value={draft.parameterCode} maxLength={64} autoFocus={!editing}
                   readOnly={editing} disabled={editing}
                   onChange={event => update({parameterCode: event.target.value})}
                   placeholder="如 PRESSURE（编码不可重复）" />
          </label>
          <label className="eq-form-field">
            <span>参数名称<em>*</em></span>
            <input value={draft.name} maxLength={100} autoFocus={editing}
                   onChange={event => update({name: event.target.value})}
                   placeholder="如 出口压力" />
          </label>
        </div>
        {editing && <p className="eq-form-hint">
          参数编码用于数据采集对接，创建后不可修改。如需更换，请停用后新建参数。
        </p>}

        <div className="eq-form-row">
          <label className="eq-form-field">
            <span>数据类型{editing ? '' : <em>*</em>}</span>
            <select value={draft.dataType} disabled={editing}
                    onChange={event => update({dataType: event.target.value})}>
              {editing && !TYPE_LABELS.has(draft.dataType)
                ? <option value={draft.dataType}>{draft.dataType}</option>
                : null}
              {DATA_TYPES.map(item => <option key={item.code} value={item.code}>{item.label}</option>)}
            </select>
          </label>
          <label className="eq-form-field">
            <span>计量单位</span>
            <select value={draft.unitCode} onChange={event => update({unitCode: event.target.value})}
                    disabled={Boolean(refError)}>
              <option value="">不设单位</option>
              {units.map(unit => <option key={unit.code} value={unit.code}>{unit.name}（{unit.code}）</option>)}
            </select>
          </label>
        </div>
        {refError && <p className="eq-form-hint">计量单位选项暂时无法读取，系统正在自动重试，已填写内容会保留。</p>}

        <div className="eq-form-row">
          <label className="eq-form-field">
            <span>小数位</span>
            <input type="number" min={0} max={10} value={draft.decimalPlaces}
                   disabled={draft.dataType !== 'DECIMAL'}
                   onChange={event => update({decimalPlaces: event.target.value})}
                   placeholder="留空按 2 位" />
          </label>
          <label className="eq-form-field">
            <span>采样周期（秒）</span>
            <input type="number" min={1} value={draft.samplingIntervalSeconds}
                   onChange={event => update({samplingIntervalSeconds: event.target.value})}
                   placeholder="留空表示不设固定周期" />
            <small className="eq-form-hint">用于持续告警的读数连续性判断；现场采集频率由采集端配置。</small>
          </label>
        </div>

        <label className="eq-sensor-switch">
          <input type="checkbox" checked={draft.enabled}
                 onChange={event => update({enabled: event.target.checked})} />
          <span>启用（停用后不再参与后续判断，历史读数保留）</span>
        </label>

        <p className="eq-form-hint">{editing
          ? '本次仅保存参数配置。告警规则请在参数列表中单独设置。'
          : '保存后可在参数列表中设置告警规则。'}</p>

        {error && <p className="eq-form-error">{error}</p>}
      </div>

      <div className="eq-dialog-foot">
        <span className="eq-spacer" />
        <button type="button" className="button" disabled={saving} onClick={onClose}>取消</button>
        <button type="button" className="button is-primary" disabled={saving}
                onClick={() => void submit()}>
          {saving ? '保存中…' : (editing ? '保存配置' : '新增参数')}
        </button>
      </div>
    </div>
  </div>;
}
