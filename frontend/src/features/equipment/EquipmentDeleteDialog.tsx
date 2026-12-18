import {useEffect, useId, useRef} from 'react';
import {Icon} from '../../components/Icon';
import type {EquipmentDetail} from '../../lib/api';
import './relationship-dialog.css';

export type EquipmentTab = 'profile' | 'sensors' | 'suppliers' | 'contracts' | 'attachments' | 'changes';
const DELETION_LINKS: Record<string, {label: string; tab: EquipmentTab}> = {
  SENSOR: {label: '查看测点', tab: 'sensors'},
  SUPPLIER: {label: '处理供应商关联', tab: 'suppliers'},
  CONTRACT: {label: '处理合同覆盖', tab: 'contracts'},
  ATTACHMENT: {label: '管理附件', tab: 'attachments'},
};

interface Props {
  detail: EquipmentDetail;
  checking: boolean;
  syncing: boolean;
  checkError: string | null;
  deleting: boolean;
  reason: string;
  deleteError: string | null;
  reasonError?: string;
  onReason: (value: string) => void;
  onConfirm: () => void;
  onClose: () => void;
  onTab: (tab: EquipmentTab) => void;
}

/** 删除入口内完成实时检查；只有检查通过，才显示不可撤销操作的确认表单。 */
export function EquipmentDeleteDialog({detail, checking, syncing, checkError, deleting, reason, deleteError,
  reasonError, onReason, onConfirm, onClose, onTab}: Props) {
  const dialogRef = useRef<HTMLDialogElement>(null);
  const cancelRef = useRef<HTMLButtonElement>(null);
  const titleId = useId();
  const descriptionId = useId();
  const ready = !checking && !checkError;
  const blocked = ready && !detail.deletion.allowed;
  const allowed = ready && detail.deletion.allowed;
  const title = checking ? '正在检查删除条件' : checkError ? '暂时无法检查删除条件'
    : blocked ? '暂时无法删除设备' : '确认删除这台设备？';

  useEffect(() => {
    const dialog = dialogRef.current!;
    const previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    dialog.showModal();
    cancelRef.current?.focus();
    return () => {
      dialog.close();
      if (previousFocus?.isConnected) previousFocus.focus();
    };
  }, []);

  return <dialog ref={dialogRef} className="eq-relation-dialog eq-equipment-delete-dialog" tabIndex={-1}
    aria-labelledby={titleId} aria-describedby={descriptionId} aria-busy={checking || deleting}
    onCancel={event => { event.preventDefault(); if (!deleting) onClose(); }}
    onClick={event => { if (event.target === event.currentTarget && !deleting) onClose(); }}>
    <div className="eq-relation-panel">
      <header className="eq-relation-heading">
        <span className="eq-relation-symbol"><Icon name="clipboard" size={23} /></span>
        <div><span className="eq-relation-eyebrow">设备档案 · 删除设备</span><h2 id={titleId}>{title}</h2></div>
        <button type="button" className="eq-relation-close" aria-label="关闭删除设备" disabled={deleting} onClick={onClose}>
          <Icon name="close" size={19} /></button>
      </header>
      <div className="eq-relation-content">
        <p id={descriptionId} className="eq-relation-description eq-equipment-delete-identity">
          <strong>{detail.name}</strong><span className="eq-relation-code">{detail.code}</span>
        </p>
        {checking && <div className="eq-loading" role="status"><span className="eq-spinner" />正在核对设备关联，请稍候…</div>}
        {!checking && checkError && <p className="eq-relation-error" role="alert"><Icon name="alert" size={16} />{checkError} 正在自动重试，恢复后将自动更新。</p>}
        {blocked && <section className="eq-deletion-review" aria-label="设备删除检查">
          <div className="eq-deletion-review-head"><Icon name="clipboard" size={18} /><strong>删除前需处理关联</strong></div>
          {detail.deletion.blockers.length > 0 ? <ul>{detail.deletion.blockers.map(blocker => <li key={blocker.type}>
            <p>{blocker.message}</p>
            {DELETION_LINKS[blocker.type] && <button type="button" onClick={() => onTab(DELETION_LINKS[blocker.type].tab)}>
              {DELETION_LINKS[blocker.type].label}<Icon name="arrow" size={12} /></button>}
          </li>)}</ul> : <p>删除条件尚未确认，系统将自动检查。</p>}
          <p className="eq-deletion-review-note">关联变更后，系统会自动更新删除条件。采集、预警、监测、巡检和维修历史应保留，停止使用时可编辑档案设为停用或报废。</p>
        </section>}
        {allowed && <>
          <p className="eq-relation-description">删除后设备不再出现在列表中；变更记录保留，仍可按原身份追溯。此操作不可撤销。</p>
          <label className="eq-form-field">
            <span>删除原因<em>*</em></span>
            <input value={reason} disabled={deleting} maxLength={1000} aria-invalid={Boolean(reasonError)}
              placeholder="例如：重复建账，与 SMELT-FUR-01 重复" onChange={event => onReason(event.target.value)} />
            {reasonError ? <small className="eq-form-error">{reasonError}</small>
              : <small className="eq-form-hint">删除原因会写入变更记录，供日后追溯。</small>}
          </label>
          {deleteError && <p className="eq-relation-error" role="alert"><Icon name="alert" size={16} />{deleteError}</p>}
        </>}
      </div>
      <footer className="eq-relation-footer">
        <button ref={cancelRef} type="button" className="eq-relation-cancel" onClick={onClose} disabled={deleting}>取消</button>
        {allowed && <button type="button" className="eq-relation-confirm" onClick={onConfirm} disabled={deleting || syncing}>
          {deleting ? '删除中…' : '确认删除'}</button>}
      </footer>
    </div>
  </dialog>;
}
