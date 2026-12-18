import { useEffect, useState } from 'react';
import { api } from '../../lib/api';
import type {
  SensorDetail, SensorLatestReading, SensorMonitoringStatus, SensorParameterEditable, SensorSummary,
} from '../../lib/api';
import { formatReadingTime, formatReadingValue, formatUnit } from '../../lib/reading';
import { limitLabels } from '../../lib/useLiveSensor';
import {useEquipmentSensor} from './useEquipmentSensor';
import { SensorReadingsDialog } from './SensorReadingsDialog';
import { SensorFormDialog } from './SensorFormDialog';
import { ParameterFormDialog } from './ParameterFormDialog';
import { ParameterRuleDialog } from './ParameterRuleDialog';
import {useEquipmentResource} from './useEquipmentResource';
import {SensorDeleteDialog} from './SensorDeleteDialog';
import './equipment.css';

/**
 * 设备详情里的"测点"页签（S1-P01/P02/P03/P04/P06/P09）。
 *
 * <p>列表与读数来自一期主数据和最新值快照，只读；新增与修改（P03/P04）写的是
 * {@code dim_sensor} 的约定主数据与 {@code p2_sensor_profile} 的扩展资料。</p>
 *
 * <p>监测状态分四态显示，不合并成一个"离线"：停用是配置决定，未知是从没采到，
 * 过期是采过但停了。三者该找的人完全不同。</p>
 */

const STATUS_LABEL: Record<SensorMonitoringStatus, string> = {
  ONLINE: '采集正常', STALE: '数据过期', UNKNOWN: '待接入数据', DISABLED: '已停用',
};

const STATUS_CLASS: Record<SensorMonitoringStatus, string> = {
  ONLINE: 'eq-badge', STALE: 'eq-badge is-warn', UNKNOWN: 'eq-badge is-muted', DISABLED: 'eq-badge is-muted',
};

/** 来源只是对接登记，不将档案种子标为正在模拟采集。 */
function sourceLabel(source: string | null): string {
  if (!source) return '未登记采集来源';
  if (source === 'DEV_DEMO_METADATA') return '演示测点';
  if (source === 'DEV_DEMO_ENERGY') return '能源演示表计';
  if (source === 'PLC' || source === 'OPC_UA' || source === 'MODBUS') return `现场采集 · ${source}`;
  return source;
}

function configurationHint(sensor: SensorDetail): string | null {
  const pending = [];
  if (sensor.parameters.length === 0) pending.push('添加监测参数');
  if (!sensor.dataSource?.trim()) pending.push('对接采集来源');
  return pending.length ? `待完善：${pending.join('、')}。` : null;
}

/**
 * 读数的显示：数值按参数精度补齐小数位，文本型直接显示文本。
 *
 * <p>精度统一由 {@link formatReadingValue} 处理，历史读数弹层用的是同一套规则，
 * 否则同一个值在参数行和历史列表会出现两种写法。</p>
 */
function readingText(reading: SensorLatestReading | undefined, decimalPlaces: number): string {
  if (!reading) return '读取中…';
  if (reading.valueText && !reading.value) return reading.valueText;
  if (reading.value == null) return '尚无读数';
  return formatReadingValue(reading.value, decimalPlaces) ?? reading.value;
}

export function SensorsTab({equipmentId, refreshToken, onChanged}: {equipmentId: string; refreshToken: number; onChanged?: () => void}) {

  const [expanded, setExpanded] = useState<string | null>(null);
  const [reading, setReading] = useState<
    {sensor: SensorSummary; parameterId: string; parameterName: string; unitCode: string | null; decimalPlaces: number} | null
  >(null);
  const [form, setForm] = useState<{sensor: SensorDetail | null} | null>(null);
  const [parameterForm, setParameterForm] = useState<
    {sensor: SensorDetail; parameter: SensorParameterEditable | null} | null>(null);
  const [parameterNotice, setParameterNotice] = useState<string | null>(null);
  const [ruleForm, setRuleForm] = useState<{sensorCode: string; parameter: SensorParameterEditable} | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<{sensor: SensorDetail; parameter?: SensorParameterEditable} | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const {detail, readings, loading: detailLoading, error: detailError} = useEquipmentSensor(expanded, reloadKey);
  const {data: rows, loading, error} = useEquipmentResource(['equipment-sensors', equipmentId, refreshToken, reloadKey],
    async signal => (await api.sensors({equipmentId, pageSize: 100}, signal)).data.items,
    {identity: ['equipment-sensors', equipmentId]},
  );

  // 切换设备时收起已展开的测点，否则会显示上一台设备的参数。
  useEffect(() => { setExpanded(null); }, [equipmentId]);

  const busy = loading && rows === null;

  return <>
    <div className="eq-section-bar">
      <h3 className="eq-section-title">测点与参数</h3>
      <span className="eq-supplier-count">{rows ? `共 ${rows.length} 个` : '读取中'}</span>
      <button type="button" className="eq-primary-button" onClick={() => setForm({sensor: null})}>
        新增测点
      </button>
    </div>

    <p className="eq-sensor-intro">测点登记监测位置；参数定义具体监测量、单位及告警规则。</p>

    {error && <div className="eq-notice"><span>!</span><div>{error} 正在自动重试…</div></div>}
    {busy && <div className="eq-loading">正在读取测点…</div>}

    {!busy && rows !== null && (rows.length === 0
      ? <p className="eq-param-empty">该设备暂未配置测点。请点击右上角「新增测点」进行添加。</p>
      : <ul className="eq-supplier-list">
        {rows.map(sensor => <li key={sensor.sensorId} className="eq-sensor-item">
          <button type="button" className="eq-sensor-head" aria-expanded={expanded === sensor.sensorId}
                  onClick={() => setExpanded(expanded === sensor.sensorId ? null : sensor.sensorId)}>
            <span className="eq-sensor-id">
              <strong><span className="eq-id-tag">测点编号</span>{sensor.sensorCode}</strong>
              <small>{sensor.name} · {sensor.sensorType ?? '类型未填'}</small>
            </span>
            <span className="eq-sensor-meta">
              {[sensor.location, sourceLabel(sensor.dataSource)].filter(Boolean).join(' · ')}
            </span>
            <span className="eq-sensor-meta">{sensor.parameterCount} 个参数</span>
            <span className={STATUS_CLASS[sensor.monitoringStatus]}>{STATUS_LABEL[sensor.monitoringStatus]}</span>
            <span className="eq-sensor-fold" aria-hidden="true">{expanded === sensor.sensorId ? '收起' : '展开'}</span>
          </button>

          {expanded === sensor.sensorId && <div className="eq-sensor-body">
            {detailLoading && <p className="eq-form-hint">正在读取参数…</p>}
            {detailError && <p className="eq-form-error">{detailError} 正在自动重试…</p>}
            {detail && detail.sensorId === sensor.sensorId && <>
              <div className="eq-sensor-detail-bar">
                <div className="eq-sensor-description">
                  {detail.purpose && <p className="eq-form-hint">监测用途：{detail.purpose}</p>}
                  {configurationHint(detail) && <p className="eq-sensor-pending">{configurationHint(detail)}</p>}
                </div>
                <div className="eq-sensor-actions" aria-label="测点操作">
                  <button type="button" className="eq-row-link" onClick={() => setForm({sensor: detail})}>编辑测点</button>
                  <button type="button" className="eq-row-link is-danger" onClick={() => setDeleteTarget({sensor: detail})}>删除测点</button>
                </div>
              </div>
              <div className="eq-parameter-section-head">
                <h4>监测参数 <span>{detail.parameterCount} 项</span></h4>
                <button type="button" className="button button-small" onClick={() => setParameterForm({sensor: detail, parameter: null})}>新增参数</button>
              </div>
              {detail.parameters.length === 0
                ? <p className="eq-param-empty">添加温度、压力等监测参数后，可查看对应读数并设置告警。</p>
                : <ul className="eq-sensor-params">
                  {detail.parameters.map(parameter => {
                    const latest = readings[parameter.parameterId];
                    return <li key={parameter.parameterId} className="eq-sensor-param">
                      <span className="eq-sensor-param-name">
                        <strong><span className="eq-id-tag">参数编码</span>{parameter.parameterCode}</strong>
                        <small>{parameter.name} · {formatUnit(parameter.unitCode) || '不设单位'}</small>
                        <small className="eq-parameter-config">
                          {!parameter.enabled ? '参数已停用' : !detail.enabled ? '所属测点已停用' : '参数已启用'}
                          {' · '}{parameter.samplingIntervalSeconds == null ? '未设采样周期' : `采样周期 ${parameter.samplingIntervalSeconds} 秒`}
                          {' · '}{parameter.rule == null ? '未配告警规则' : !parameter.rule.enabled ? '告警已停用'
                            : parameter.rule.alarmLower == null && parameter.rule.alarmUpper == null ? '待设置报警限值'
                            : !parameter.enabled || !detail.enabled ? '告警暂停判断' : '告警已启用'}
                        </small>
                      </span>
                      <span className="eq-sensor-value">
                        <span className="eq-sensor-reading-label">最新读数</span>
                        <b>{readingText(latest, parameter.decimalPlaces)}</b>
                        <small>
                          {latest?.collectTime
                            ? [STATUS_LABEL[latest.monitoringStatus], latest.value != null || latest.valueText != null ? limitLabels[latest.limitStatus ?? ''] : null,
                              formatReadingTime(latest.collectTime)].filter(Boolean).join(' · ')
                            : !parameter.enabled || !detail.enabled ? '已停用，历史读数保留' : '接入采集后自动更新'}
                        </small>
                      </span>
                      <span className="eq-sensor-param-actions">
                        <button type="button" className="eq-row-link"
                                onClick={() => setParameterForm({sensor: detail, parameter})}>
                          编辑参数
                        </button>
                        <button type="button" className="eq-row-link"
                                onClick={() => setReading({
                                  sensor, parameterId: parameter.parameterId,
                                  parameterName: `${parameter.parameterCode} ${parameter.name}`,
                                  unitCode: parameter.unitCode, decimalPlaces: parameter.decimalPlaces,
                                })}>
                          读数历史
                        </button>
                        <button type="button" className="eq-row-link"
                          disabled={!['DECIMAL', 'INTEGER'].includes(parameter.dataType) && parameter.rule == null}
                          title={!['DECIMAL', 'INTEGER'].includes(parameter.dataType) ? '阈值告警仅适用于数值或整数参数' : '独立配置报警限值和触发方式'}
                          onClick={() => setRuleForm({sensorCode: detail.sensorCode, parameter})}>
                          告警规则
                        </button>
                        <button type="button" className="eq-row-link is-danger"
                          onClick={() => setDeleteTarget({sensor: detail, parameter})}>删除参数</button>
                      </span>
                    </li>;
                  })}
                </ul>}
            </>}
          </div>}
        </li>)}
      </ul>)}

    {parameterNotice && <p className="eq-form-hint">上次保存：{parameterNotice}</p>}

    {reading && <SensorReadingsDialog
      parameterId={reading.parameterId}
      title={`测点编号 ${reading.sensor.sensorCode} · 参数 ${reading.parameterName}`}
      unitCode={reading.unitCode}
      decimalPlaces={reading.decimalPlaces}
      onClose={() => setReading(null)} />}

    {form && <SensorFormDialog
      sensor={form.sensor}
      equipmentId={equipmentId}
      onClose={() => setForm(null)}
      onSaved={() => { setForm(null); setExpanded(null); setReloadKey(key => key + 1); onChanged?.(); }} />}

    {parameterForm && <ParameterFormDialog
      sensorId={parameterForm.sensor.sensorId}
      sensorCode={parameterForm.sensor.sensorCode}
      parameter={parameterForm.parameter}
      onClose={() => setParameterForm(null)}
      onSaved={result => {
        setParameterForm(null);
        // 改没改规则、有没有结束事件，由服务端的生效说明来讲，前端不复述自己的猜测。
        setParameterNotice(result?.effectNote ?? null);
        setReloadKey(key => key + 1);
        onChanged?.();
      }} />}

    {ruleForm && <ParameterRuleDialog parameter={ruleForm.parameter} sensorCode={ruleForm.sensorCode}
      onClose={() => setRuleForm(null)} onSaved={result => {
        setRuleForm(null); setParameterNotice(result.effectNote); setReloadKey(key => key + 1); onChanged?.();
      }} />}

    {deleteTarget && <SensorDeleteDialog sensor={deleteTarget.sensor} parameter={deleteTarget.parameter}
      onClose={() => setDeleteTarget(null)}
      onDeleted={() => {
        if (!deleteTarget.parameter) setExpanded(null);
        setDeleteTarget(null); setReloadKey(key => key + 1); onChanged?.();
      }}
      onEdit={() => {
        if (deleteTarget.parameter) setParameterForm({sensor: deleteTarget.sensor, parameter: deleteTarget.parameter});
        else setForm({sensor: deleteTarget.sensor});
        setDeleteTarget(null);
      }} />}
  </>;
}
