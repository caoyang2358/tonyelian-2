import {useEffect, useId, useRef, useState} from 'react';
import {ApiError, api} from '../../lib/api';
import type {SensorDetail, SensorParameterEditable} from '../../lib/api';
import {Icon} from '../../components/Icon';
import {useEquipmentResource} from './useEquipmentResource';
import './relationship-dialog.css';

export function SensorDeleteDialog({sensor, parameter, onClose, onDeleted, onEdit}: {
  sensor: SensorDetail; parameter?: SensorParameterEditable;
  onClose: () => void; onDeleted: () => void; onEdit: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const cancel = useRef<HTMLButtonElement>(null);
  const inFlight = useRef(false);
  const titleId = useId();
  const [reason, setReason] = useState('');
  const [requestId, setRequestId] = useState(() => crypto.randomUUID());
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [revision, setRevision] = useState(0);
  const kind = parameter ? '参数' : '测点';
  const {data: check, loading, error: readError} = useEquipmentResource(
    ['sensor-delete-check', sensor.sensorId, parameter?.parameterId, revision],
    async signal => {
      if (parameter) return (await api.parameterDeletionCheck(parameter.parameterId, signal)).data;
      const value = (await api.sensorDetail(sensor.sensorId, signal)).data;
      return {...value.deletion, version: value.version};
    }, {identity: ['sensor-delete-check', sensor.sensorId, parameter?.parameterId]},
  );
  useEffect(() => {
    const element = dialog.current!;
    const previous = document.activeElement;
    const overflow = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    element.showModal(); cancel.current?.focus();
    return () => {
      element.close(); document.body.style.overflow = overflow;
      if (previous instanceof HTMLElement && previous.isConnected) previous.focus();
    };
  }, []);

  async function remove() {
    if (inFlight.current || loading || readError || !check?.allowed) return;
    if (!reason.trim()) { setError('请填写删除原因。'); return; }
    inFlight.current = true; setBusy(true); setError(null);
    let operatorName = '设备管理员';
    try { operatorName = localStorage.getItem('eq-operator-name')?.trim() || operatorName; } catch { /* 使用默认操作人 */ }
    try {
      const meta = {requestId, operatorName, expectedVersion: check.version, reason: reason.trim()};
      if (parameter) await api.deleteSensorParameter(parameter.parameterId, meta);
      else await api.deleteSensor(sensor.sensorId, meta);
      onDeleted();
    } catch (failure) {
      setError(failure instanceof ApiError ? failure.message : '删除未完成，请稍后重试。');
      setRevision(value => value + 1);
      if (failure instanceof ApiError && failure.code === 'VERSION_CONFLICT') setRequestId(crypto.randomUUID());
    } finally { inFlight.current = false; setBusy(false); }
  }

  return <dialog ref={dialog} className="eq-relation-dialog" aria-labelledby={titleId} aria-busy={busy}
    onCancel={event => {event.preventDefault(); if (!inFlight.current) onClose();}}
    onClick={event => {if (event.target === event.currentTarget && !inFlight.current) onClose();}}>
    <div className="eq-relation-panel">
      <header className="eq-relation-heading">
        <span className="eq-relation-symbol"><Icon name="trash" size={24} /></span>
        <div><span className="eq-relation-eyebrow">测点与参数管理</span><h2 id={titleId}>删除{kind}</h2></div>
        <button className="eq-relation-close" aria-label="关闭删除窗口" disabled={busy} onClick={onClose}><Icon name="close" size={18} /></button>
      </header>
      <div className="eq-relation-content">
        <dl className="eq-relation-details">
          <div><dt>所属测点</dt><dd><strong>{sensor.name}</strong><span className="eq-relation-code">{sensor.sensorCode}</span></dd></div>
          {parameter && <div><dt>待删除参数</dt><dd><strong>{parameter.name}</strong><span className="eq-relation-code">{parameter.parameterCode}</span></dd></div>}
        </dl>
        {readError ? <p role="alert" className="eq-relation-error">删除条件暂时无法读取，正在自动重试。</p>
          : !check ? <p className="eq-form-hint">正在核对采集记录及业务引用…</p>
          : !check.allowed ? <div className="eq-delete-blockers" role="status">
            <strong>该{kind}已被使用，请保留并停用</strong>
            <ul>{check.blockers.map(blocker => <li key={blocker.type}>{blocker.message}</li>)}</ul>
          </div> : <>
            <p className="eq-relation-description">{parameter
              ? '该参数没有采集或业务记录，可删除误建配置。所属测点及其他参数保留。'
              : `该测点没有采集或业务记录，删除时会一并清理其 ${sensor.parameterCount} 个参数和组网节点。`}</p>
            <label className="eq-form-field"><span>删除原因<em>*</em></span>
              <input value={reason} maxLength={1000} disabled={busy} placeholder={`如：误建${kind}，重复配置`}
                onChange={event => {setReason(event.target.value); setRequestId(crypto.randomUUID()); setError(null);}} />
            </label>
            <p className="eq-form-hint">删除后无法恢复。配置及规则快照会写入变更记录。</p>
          </>}
        {error && <p className="eq-relation-error" role="alert">{error}</p>}
      </div>
      <footer className="eq-relation-footer">
        <button ref={cancel} type="button" className="eq-relation-cancel" disabled={busy} onClick={onClose}>取消</button>
        {check && !check.allowed && !readError
          ? <button type="button" className="eq-relation-confirm" onClick={onEdit}>前往停用{kind}</button>
          : <button type="button" className="eq-relation-confirm" disabled={busy || loading || Boolean(readError) || !check?.allowed || !reason.trim()}
              onClick={() => void remove()}>{busy ? '正在删除…' : `确认删除${kind}`}</button>}
      </footer>
    </div>
  </dialog>;
}
