import { useEffect, useState } from 'react';
import { api } from '../../lib/api';
import type { PageResult, SensorHistoryRecord, SensorRuleVersion } from '../../lib/api';
import { formatReadingQuality, formatReadingTime as formatTime, formatReadingValue, formatUnit } from '../../lib/reading';
import { nowIso } from '../../lib/dataClock';
import {useEquipmentResource} from './useEquipmentResource';
import './equipment.css';

/**
 * 参数读数与规则的只读弹层（S1-P10/P11）。
 *
 * <p>历史读的是原始采集记录，规则读的是不可覆盖的版本快照。两者都不提供编辑入口——
 * 改规则要走 P08 的整单保存（还要在同一事务里结束受影响事件），不是这里顺手能改的。</p>
 *
 * <p>空态要能区分"区间内没有数据"和"接口失败"：现场排查时把失败当成"没数据"，
 * 会得出完全相反的结论。</p>
 */

type Mode = 'history' | 'rules';

function toInputValue(date: Date): string {
  const pad = (value: number) => String(value).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

/** 采集来源对用户可读化。DEMO-SEED 是联调脚本写入的固定标识，直接显示会像生产系统代号。 */
function sourceSystemLabel(source: string | null): string {
  if (!source) return '来源未标';
  if (source === 'DEMO-SEED') return '演示数据（脚本生成）';
  if (source === 'DEMO-LIVE') return '模拟采集';
  return source;
}

/** 默认查最近 24 小时：现场最常见的诉求是"刚才那波数据到底有没有"。 */
function defaultRange(): {from: string; to: string} {
  // 初始化的服务端时钟是一次性快照。截止不含且选择器精确到分钟，取下一分钟才包含最新采样。
  const now = new Date(Math.max(Date.now(), Date.parse(nowIso())));
  now.setMinutes(now.getMinutes() + 1, 0, 0);
  return {from: toInputValue(new Date(now.getTime() - 24 * 3600 * 1000)), to: toInputValue(now)};
}

export function SensorReadingsDialog({parameterId, title, unitCode, decimalPlaces, onClose}: {
  parameterId: string; title: string; unitCode: string | null; decimalPlaces: number; onClose: () => void;
}) {
  const [mode, setMode] = useState<Mode>('history');
  const [range, setRange] = useState(defaultRange);
  const [page, setPage] = useState(1);
  const [customRange, setCustomRange] = useState(false);

  useEffect(() => { setPage(1); }, [mode]);

  const {data, loading, error} = useEquipmentResource(
    ['equipment-sensor-records', parameterId, mode, page, range.from, range.to, customRange], async signal => {
      if (mode === 'rules') return {mode, range: null, result: (await api.sensorRuleVersions(parameterId, page, 20, signal)).data};
      const activeRange = customRange ? range : defaultRange();
      return {mode, range: activeRange, result: (await api.sensorHistory(parameterId, {...activeRange, page, pageSize: 20}, signal)).data};
    },
  );
  const history = data?.mode === 'history' ? data.result as PageResult<SensorHistoryRecord> : null;
  const rules = data?.mode === 'rules' ? data.result as PageResult<SensorRuleVersion> : null;
  const displayRange = customRange ? range : data?.range ?? range;

  const current = mode === 'history' ? history : rules;
  const totalPages = current ? Math.max(1, Math.ceil((current.total ?? 0) / (current.pageSize ?? 20))) : 1;

  return <div className="eq-overlay" role="presentation"
              onMouseDown={event => { if (event.target === event.currentTarget) onClose(); }}>
    <div className="eq-dialog-wrap" role="dialog" aria-modal="true" aria-label="参数读数与规则">
      <div className="eq-dialog-head">
        <h2>{title}</h2>
        <p>只读视图：读数来自原始采集记录，按参数精度显示；规则按版本留痕，不可修改</p>
      </div>

      <div className="eq-dialog-body">
        <div className="eq-sensor-tabs" role="tablist" aria-label="视图切换">
          <button type="button" role="tab" aria-selected={mode === 'history'} className="eq-tab"
                  onClick={() => setMode('history')}>历史读数</button>
          <button type="button" role="tab" aria-selected={mode === 'rules'} className="eq-tab"
                  onClick={() => setMode('rules')}>规则版本</button>
        </div>

        {mode === 'history' && <div className="eq-sensor-range">
          <label className="eq-form-field">
            <span>起始</span>
            <input type="datetime-local" value={displayRange.from}
                   onChange={event => { setCustomRange(true); setPage(1); setRange({...displayRange, from: event.target.value}); }} />
          </label>
          <label className="eq-form-field">
            <span>截止（不含）</span>
            <input type="datetime-local" value={displayRange.to}
                   onChange={event => { setCustomRange(true); setPage(1); setRange({...displayRange, to: event.target.value}); }} />
          </label>
          <small className="eq-form-hint">单次查询区间不超过 92 天，超出会被服务端拒绝。</small>
        </div>}

        {error && <div className="eq-notice"><span>!</span><div>{error} 正在自动重试…</div></div>}
        {loading && <p className="eq-form-hint">正在读取…</p>}

        {!loading && mode === 'history' && history && (history.items.length === 0
          ? <p className="eq-param-empty">该区间尚无原始采集记录，请核对采集接入及查询时间。</p>
          : <ul className="eq-sensor-records">
            {history.items.map(record => <li key={record.recordId} className="eq-sensor-record">
              <span className="eq-sensor-record-time">{formatTime(record.collectTime)}</span>
              <span className="eq-sensor-record-value">
                {record.valueText && !record.value
                  ? record.valueText
                  : (formatReadingValue(record.value, decimalPlaces) ?? '—')}
                <small>{formatUnit(record.sourceUnit ?? unitCode)}</small>
              </span>
              <span className="eq-sensor-record-meta">
                {formatReadingQuality(record.qualityCode)} · {sourceSystemLabel(record.sourceSystem)}
              </span>
            </li>)}
          </ul>)}

        {!loading && mode === 'rules' && rules && (rules.items.length === 0
          ? <p className="eq-param-empty">尚未配置告警规则。可在参数的「告警规则」中设置。</p>
          : <ul className="eq-sensor-records">
            {rules.items.map(version => <li key={version.ruleVersionId} className="eq-sensor-rule">
              <div className="eq-sensor-rule-head">
                <strong>v{version.ruleVersion}</strong>
                <span className={version.rule.enabled ? 'eq-badge' : 'eq-badge is-muted'}>
                  {version.rule.enabled ? '该版启用' : '该版停用'}
                </span>
                <small>{formatTime(version.effectiveAt)} · {version.operatorName}</small>
              </div>
              <div className="eq-sensor-rule-body">
                <span>正常 [{version.rule.normalLower ?? '—'}, {version.rule.normalUpper ?? '—'}]</span>
                <span>报警 [{version.rule.alarmLower ?? '—'}, {version.rule.alarmUpper ?? '—'}]</span>
                <span>
                  {version.rule.triggerMode === 'IMMEDIATE' ? '立即触发'
                    : version.rule.triggerMode === 'SUSTAINED' ? `持续 ${version.rule.durationSeconds ?? 0} 秒`
                    : '触发方式未配'}
                </span>
                <span>{formatUnit(version.rule.unitCode ?? unitCode) || '单位未配'}</span>
              </div>
              {version.reason && <p className="eq-form-hint">修改原因：{version.reason}</p>}
              {version.affectedEventIds.length > 0 && <p className="eq-form-hint">
                这一版接手时结束了 {version.affectedEventIds.length} 条活动事件（原因 RULE_CHANGED）
              </p>}
            </li>)}
          </ul>)}

        {current && (current.total ?? 0) > (current.pageSize ?? 20) && <div className="eq-sensor-pager">
          <button type="button" className="button" disabled={page <= 1} onClick={() => setPage(page - 1)}>上一页</button>
          <span>{page} / {totalPages}</span>
          <button type="button" className="button" disabled={page >= totalPages} onClick={() => setPage(page + 1)}>下一页</button>
        </div>}
      </div>

      <div className="eq-dialog-foot">
        <span className="eq-spacer" />
        <button type="button" className="button" onClick={onClose}>关闭</button>
      </div>
    </div>
  </div>;
}
