import {useEffect, useId, useRef, useState} from 'react';
import {Icon} from '../../components/Icon';
import {ApiError} from '../../lib/api';
import './relationship-dialog.css';
import {equipmentChanged} from './useEquipmentResource';

interface Props {
  kind: 'supplier' | 'contract' | 'attachment';
  name: string;
  summary: string;
  equipmentName: string;
  equipmentCode: string;
  onConfirm: () => Promise<void>;
  onClose: () => void;
}

/** 关联调整与附件删除共用确认界面；原生 dialog 提供焦点隔离与顶层遮罩。 */
export function RelationshipConfirmDialog({kind, name, summary, equipmentName, equipmentCode, onConfirm, onClose}: Props) {
  const dialogRef = useRef<HTMLDialogElement>(null);
  const cancelRef = useRef<HTMLButtonElement>(null);
  const pendingRef = useRef(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const titleId = useId();
  const descriptionId = useId();
  const supplier = kind === 'supplier';
  const attachment = kind === 'attachment';
  const title = attachment ? '删除设备附件' : supplier ? '解除供应商关联' : '移出合同覆盖';

  useEffect(() => {
    const dialog = dialogRef.current!;
    const previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const previousOverflow = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    dialog.showModal();
    cancelRef.current?.focus();
    return () => {
      dialog.close();
      document.body.style.overflow = previousOverflow;
      if (previousFocus?.isConnected) previousFocus.focus();
    };
  }, []);

  async function confirm() {
    if (pendingRef.current) return;
    pendingRef.current = true;
    dialogRef.current?.focus();
    setPending(true);
    setError(null);
    try {
      await onConfirm();
      onClose();
    } catch (failure: unknown) {
      if (failure instanceof ApiError && failure.code === 'VERSION_CONFLICT') equipmentChanged();
      setError(failure instanceof ApiError
        ? failure.code === 'VERSION_CONFLICT'
          ? '资料已更新，列表正在自动同步。请核对后重新操作。'
          : failure.message
        : '暂时未能完成操作，请稍后重试。');
    } finally {
      pendingRef.current = false;
      setPending(false);
    }
  }

  return <dialog ref={dialogRef} className="eq-relation-dialog" tabIndex={-1} aria-labelledby={titleId}
    aria-describedby={descriptionId} aria-busy={pending}
    onCancel={event => { event.preventDefault(); if (!pendingRef.current) onClose(); }}
    onKeyDown={event => {
      if (event.key === 'Tab') {
        event.preventDefault();
        const buttons = Array.from(event.currentTarget.querySelectorAll<HTMLButtonElement>('button:not(:disabled)'));
        if (buttons.length) {
          const index = buttons.indexOf(document.activeElement as HTMLButtonElement);
          const next = index < 0 ? event.shiftKey ? buttons.length - 1 : 0
            : (index + (event.shiftKey ? -1 : 1) + buttons.length) % buttons.length;
          buttons[next].focus();
        }
        return;
      }
      if (event.key !== 'Escape') return;
      event.preventDefault(); event.stopPropagation();
      if (!pendingRef.current) onClose();
    }}
    onClick={event => { if (event.target === event.currentTarget && !pendingRef.current) onClose(); }}>
    <div className="eq-relation-panel">
      <header className="eq-relation-heading">
        <span className="eq-relation-symbol"><Icon name={attachment ? 'trash' : 'unlink'} size={24} /></span>
        <div><span className="eq-relation-eyebrow">{attachment ? '设备资料管理' : '设备关联管理'}</span><h2 id={titleId}>{title}</h2></div>
        <button type="button" className="eq-relation-close" aria-label="关闭确认窗口" disabled={pending}
          onClick={onClose}><Icon name="close" size={18} /></button>
      </header>
      <div className="eq-relation-content">
        <p className="eq-relation-description" id={descriptionId}>
          {attachment ? '确认删除以下设备附件？删除后将无法查看或下载。' : supplier ? '确认解除以下供应商与当前设备的关联？' : '确认将当前设备移出以下合同的覆盖范围？'}
        </p>
        <dl className="eq-relation-details">
          <div className="eq-relation-device"><dt><Icon name="equipment" size={17} />当前设备</dt>
            <dd><strong>{equipmentName}</strong><span className="eq-relation-code">{equipmentCode}</span></dd></div>
          <div><dt><Icon name={supplier ? 'inventory' : 'document'} size={17} />{attachment ? '待删除附件' : supplier ? '关联供应商' : '维保合同'}</dt>
            <dd><strong>{name}</strong>{summary && <span className="eq-relation-summary">{summary}</span>}</dd></div>
        </dl>
        <div className="eq-relation-note"><Icon name="document" size={17} /><p>
          {attachment ? '文件删除后无法恢复，请确认不再需要。' : supplier ? '供应商档案与其他设备的关联将继续保留。' : '合同资料、已上传文件及其他设备的覆盖关系将继续保留。'}
          <span>{attachment ? '被知识库或维修记录引用时将保留文件，并提示先解除引用。' : '本次操作仅调整当前设备的关联范围。'}</span>
        </p></div>
        {error && <p className="eq-relation-error" role="alert"><Icon name="alert" size={16} />{error}</p>}
      </div>
      <footer className="eq-relation-footer">
        <button ref={cancelRef} type="button" className="eq-relation-cancel" disabled={pending} onClick={onClose}>取消</button>
        <button type="button" className="eq-relation-confirm" disabled={pending} onClick={() => void confirm()}>
          {pending ? <><span className="eq-relation-spinner" />正在处理…</> : attachment ? '确认删除附件' : supplier ? '确认解除关联' : '确认移出设备'}
        </button>
      </footer>
    </div>
  </dialog>;
}
