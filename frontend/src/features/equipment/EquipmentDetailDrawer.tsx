import { EquipmentGlyph } from '../../components/EquipmentGlyph';
import { useEffect, useRef, useState } from 'react';
import { ApiError, api } from '../../lib/api';
import type { EquipmentDetail, ReferenceData } from '../../lib/api';
import { SupplierTab } from './SupplierTab';
import { ContractTab } from './ContractTab';
import { AttachmentTab } from './AttachmentTab';
import { SensorsTab } from './SensorsTab';
import { FIELD_LABELS, isPlaceholderPerson } from './fieldLabels';
import { dueClass, dueHint } from './maintenanceDue';
import { EquipmentDeleteDialog } from './EquipmentDeleteDialog';
import type { EquipmentTab } from './EquipmentDeleteDialog';
import {equipmentChanged, useEquipmentResource} from './useEquipmentResource';
import './equipment.css';

/** 与新增/编辑弹窗共用同一个记住的操作人，避免两处显示不一致。 */
function rememberedOperator(): string {
  try { return window.localStorage.getItem('eq-operator-name')?.trim() || '设备管理员'; }
  catch { return '设备管理员'; }
}

function newRequestId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') return crypto.randomUUID();
  return `${Date.now().toString(16)}-${Math.random().toString(16).slice(2, 10)}`;
}

const OPERATION_LABELS: Record<string, string> = { CREATE: '新增', UPDATE: '更正', DELETE: '删除' };

/**
 * 原因标签按动作分开写。
 *
 * <p>新增记录里的 reason 解释的是「这份档案怎么来的」，不是「为什么改」，
 * 沿用「更正原因」会让人以为建档那一刻设备被改过。</p>
 */
const REASON_LABELS: Record<string, string> = { CREATE: '建档说明', UPDATE: '更正原因', DELETE: '删除原因' };

function text(value: string | null | undefined): string {
  return value == null || value === '' ? '—' : value;
}

function formatTime(value: string | null): string {
  if (!value) return '—';
  const date = new Date(value);
  if (!Number.isFinite(date.getTime())) return value;
  return date.toLocaleString('zh-CN', {hour12: false, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit'});
}

function statusClass(status: string | null): string {
  if (status === 'IN_USE') return 'is-in-use';
  if (status === 'STOPPED') return 'is-stopped';
  if (status === 'SCRAPPED') return 'is-scrapped';
  return '';
}

function Field({label, value, unknown}: {label: string; value: string | null; unknown?: boolean}) {
  return <div className="eq-field"><dt>{label}</dt><dd className={unknown ? 'eq-unknown' : undefined}>{text(value)}</dd></div>;
}

function ProfileTab({detail, options}: {detail: EquipmentDetail; options: ReferenceData | null}) {
  const profile = detail.profile;
  const typeName = profile.typeCode
    ? options?.equipmentTypes.find(item => item.code === profile.typeCode)?.name ?? profile.typeCode
    : null;
  const statusName = profile.managementStatus
    ? options?.equipmentManagementStatuses.find(item => item.code === profile.managementStatus)?.name ?? profile.managementStatus
    : null;
  const missing = detail.missingFields.map(field => FIELD_LABELS[field] ?? field);
  return <>
    <section className="eq-section">
      <h3 className="eq-section-title">设备身份</h3>
      <dl className="eq-grid">
        <Field label="所属车间" value={detail.workshopName} />
        <Field label="责任人" value={detail.responsiblePerson} unknown={isPlaceholderPerson(detail.responsiblePerson)} />
        <div className="eq-field">
          <dt>管理状态</dt>
          <dd>{statusName
            ? <span className={`eq-badge ${statusClass(profile.managementStatus)}`}>{statusName}</span>
            : <span className="eq-unknown">—</span>}</dd>
        </div>
        <div className="eq-field">
          <dt>系统启用</dt>
          <dd className={detail.enabled ? undefined : 'eq-unknown'}>
            {detail.enabled ? '已启用' : '已停用'}
            <span className="eq-subtle">系统内是否可用，不影响管理状态</span>
          </dd>
        </div>
      </dl>
    </section>

    <section className="eq-section">
      <h3 className="eq-section-title">档案信息</h3>
      <dl className="eq-grid">
        <Field label="设备类型" value={typeName} unknown={!typeName} />
        <Field label="型号" value={profile.model} unknown={!profile.model} />
        <Field label="安装位置" value={profile.installationLocation} unknown={!profile.installationLocation} />
        <Field label="制造厂家" value={profile.manufacturer} unknown={!profile.manufacturer} />
        <Field label="出厂编号" value={profile.factorySerialNo} unknown={!profile.factorySerialNo} />
        <Field label="预计使用年限" value={profile.expectedLifeYears == null ? null : `${profile.expectedLifeYears} 年`} unknown={profile.expectedLifeYears == null} />
        <Field label="购置日期" value={profile.purchasedOn} unknown={!profile.purchasedOn} />
        <Field label="投用日期" value={profile.commissionedOn} unknown={!profile.commissionedOn} />
        <div className="eq-field">
          <dt>质保到期日</dt>
          <dd className={profile.warrantyExpiresOn ? undefined : 'eq-unknown'}>
            <span className="eq-due-cell">
              <span className="eq-due-date">{profile.warrantyExpiresOn ?? '期限未填'}</span>
              {profile.warrantyExpiresOn && <span className={`eq-due-hint ${dueClass(detail.warrantyExpiryState)}`}>
                {dueHint(detail.warrantyRemainingDays)}
              </span>}
            </span>
          </dd>
        </div>
        <div className="eq-field">
          <dt>维保到期</dt>
          <dd className={detail.maintenanceDueDate ? undefined : 'eq-unknown'}>
            <span className="eq-due-cell">
              <span className="eq-due-date">{detail.maintenanceDueDate ?? '期限未填'}</span>
              {detail.maintenanceDueDate && <span className={`eq-due-hint ${dueClass(detail.maintenanceExpiryState)}`}>
                {dueHint(detail.maintenanceRemainingDays)}
              </span>}
            </span>
          </dd>
        </div>
      </dl>
    </section>

    <section className="eq-section">
      <h3 className="eq-section-title">技术参数</h3>
      {profile.technicalParameters.length === 0
        ? <p className="eq-form-hint">尚未录入技术参数。</p>
        : <table className="eq-params">
          <thead><tr><th scope="col">参数</th><th scope="col">值</th><th scope="col">单位</th></tr></thead>
          <tbody>{profile.technicalParameters.map(item => <tr key={item.key}>
            <td>{item.label}<span className="eq-code" style={{display: 'block'}}>{item.key}</span></td>
            <td>{item.value === null ? '—' : typeof item.value === 'boolean' ? (item.value ? '是' : '否') : String(item.value)}</td>
            <td>{text(item.unitLabel)}</td>
          </tr>)}</tbody>
        </table>}
    </section>
    {missing.length > 0 && <div className="eq-notice">
      <span>!</span>
      <div><strong>档案待补充</strong><br />{missing.join('、')} 尚未填写，补齐后才能进入完整业务流程。</div>
    </div>}
  </>;
}

function ChangesTab({equipmentId, refreshToken}: {equipmentId: string; refreshToken: number}) {
  const [page, setPage] = useState(1);
  const {data, loading, error, refreshing: more} = useEquipmentResource(['equipment-changes', equipmentId, refreshToken, page], async signal => {
    const pages = await Promise.all(Array.from({length: page}, (_, index) => api.equipmentChanges(equipmentId, index + 1, 20, signal)));
    return {items: pages.flatMap(result => result.data.items), total: pages[0].data.total};
  }, {identity: ['equipment-changes', equipmentId]});
  const items = data?.items ?? [];
  const total = data?.total ?? null;

  if (loading) return <div className="eq-loading"><span className="eq-spinner" />正在读取变更记录…</div>;
  if (error && !data) return <div className="eq-alert is-error">{error} 正在自动重试…</div>;
  if (items.length === 0) return <p className="eq-form-hint">这台设备还没有变更记录。</p>;

  return <>
    {error && <div className="eq-alert is-error">{error} 正在自动重试，暂时显示上次记录。</div>}
    <ul className="eq-timeline">{items.map(item => <li key={item.id} className={`is-${item.operation.toLowerCase()}`}>
      <div className="eq-timeline-head">
        <strong>{OPERATION_LABELS[item.operation] ?? item.operation}</strong>
        {/* 只有更正才有「改前 → 改后」两个版本；新增是建档、删除之后不再有版本，
            硬凑成 v0 → v0 或 v4 → v0 只会被读成版本回退了。 */}
        {item.operation === 'UPDATE' && item.versionBefore !== null && item.versionAfter !== null
          ? <span className="eq-badge">v{item.versionBefore} → v{item.versionAfter}</span>
          : item.operation === 'CREATE' ? <span className="eq-badge">建档</span> : null}
      </div>
      <p className="eq-timeline-meta">{item.operatorName} · {formatTime(item.recordedAt)}</p>
      {item.reason && <p className="eq-timeline-reason">{REASON_LABELS[item.operation] ?? '说明'}：{item.reason}</p>}
      {item.after != null && <details>
        <summary>{item.operation === 'CREATE' ? '查看建档时档案' : '查看变更后快照'}</summary>
        <pre>{JSON.stringify(item.after, null, 2)}</pre>
      </details>}
    </li>)}</ul>
    {total !== null && items.length < total && <button type="button" className="eq-add-param" onClick={() => setPage(value => value + 1)} disabled={more}>
      {more ? '读取中…' : `加载更多（已显示 ${items.length} / ${total} 条）`}
    </button>}
  </>;
}

export interface DrawerProps {
  inline?: boolean;
  equipmentId: string;
  options: ReferenceData | null;
  refreshToken: number;
  onClose: () => void;
  onEdit: (detail: EquipmentDetail) => void;
  /** 删除成功后通知列表：关闭抽屉、刷新数据并提示结果。 */
  onDeleted: (detail: EquipmentDetail) => void;
  /** 测点增删会改变页首「关联测点」统计，留给外层同步 overview。 */
  onSensorsChanged?: () => void;
}

export function EquipmentDetailDrawer({inline = false, equipmentId, options, refreshToken, onClose, onEdit, onDeleted, onSensorsChanged}: DrawerProps) {
  const [tab, setTab] = useState<EquipmentTab>('profile');
  const [linkedTabRevision, setLinkedTabRevision] = useState(0);
  const [confirmChecking, setConfirmChecking] = useState(false);
  const [confirming, setConfirming] = useState(false);
  const [reason, setReason] = useState('');
  const [requestId, setRequestId] = useState(newRequestId);
  const [deleting, setDeleting] = useState(false);
  const [deleteError, setDeleteError] = useState<string | null>(null);
  const [deleteFields, setDeleteFields] = useState<Record<string, string>>({});
  const closeRef = useRef<HTMLButtonElement>(null);
  const deletionPending = useRef(false);
  const {data: detail, loading, error, refreshing: checking, refresh: recheck} = useEquipmentResource(
    ['equipment-detail', equipmentId, refreshToken, tab], async signal => (await api.equipmentDetail(equipmentId, signal)).data,
    {identity: ['equipment-detail', equipmentId], enabled: !deleting},
  );
  useEffect(() => { if (!checking) setConfirmChecking(false); }, [checking]);

  useEffect(() => { closeRef.current?.focus(); }, []);
  useEffect(() => {
    if (inline && !confirming) return;
    const {body, documentElement} = document;
    const previousOverflow = body.style.overflow;
    const previousPadding = body.style.paddingRight;
    // 隐藏滚动条会让可视宽度瞬间增加一个滚动条的宽度，页面内容会横向跳一下。
    // 补上等宽内边距，开合抽屉前后内容位置保持不变。
    const scrollbar = window.innerWidth - documentElement.clientWidth;
    body.style.overflow = 'hidden';
    if (scrollbar > 0) body.style.paddingRight = `${scrollbar}px`;
    const onKey = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') return;
      // 原生删除弹窗自行处理 Escape，防止同时关闭设备详情。
      if (confirming) return;
      onClose();
    };
    document.addEventListener('keydown', onKey);
    return () => {
      body.style.overflow = previousOverflow;
      body.style.paddingRight = previousPadding;
      document.removeEventListener('keydown', onKey);
    };
  }, [onClose, confirming, deleting, inline]);

  const openConfirm = () => {
    if (!detail || deleting) return;
    setRequestId(newRequestId());
    setReason('');
    setDeleteError(null);
    setDeleteFields({});
    setConfirmChecking(true);
    recheck();
    setConfirming(true);
  };

  const changeReason = (value: string) => {
    setReason(value);
    // 内容变了就换请求编号，避免被幂等表判成"同号不同内容"。
    setRequestId(newRequestId());
    setDeleteFields(previous => ({...previous, reason: ''}));
  };

  const submitDelete = () => {
    if (!detail || !detail.deletion.allowed || checking || error || deletionPending.current) return;
    const trimmed = reason.trim();
    if (!trimmed) { setDeleteFields({reason: '删除原因不得为空。'}); return; }
    deletionPending.current = true;
    setDeleting(true); setDeleteError(null); setDeleteFields({});
    api.deleteEquipment(detail.id, {
      requestId, operatorName: rememberedOperator(),
      expectedVersion: detail.version, reason: trimmed,
    })
      .then(() => { deletionPending.current = false; setDeleting(false); setConfirming(false); onDeleted(detail); })
      .catch((cause: unknown) => {
        deletionPending.current = false; setDeleting(false);
        if (!(cause instanceof ApiError)) { setDeleteError('删除失败，请稍后重试。'); return; }
        if (cause.code === 'VERSION_CONFLICT') {
          setDeleteError('设备资料已更新，正在重新检查；请取消后核对再操作。'); recheck();
        } else if (cause.code === 'RELATED_DATA_EXISTS') {
          setDeleteError(cause.message); recheck();
        } else if (Object.keys(cause.fields).length > 0) {
          setDeleteFields(cause.fields);
        } else {
          setDeleteError(cause.message);
        }
      });
  };

  const titleId = inline ? 'asset-profile-title' : 'eq-drawer-title';
  return <div className={inline ? 'asset-profile' : 'eq-overlay'} onClick={event => { if (!inline && event.target === event.currentTarget) onClose(); }}>
    <aside className="eq-drawer" role={inline ? 'region' : 'dialog'} aria-modal={inline ? undefined : true} aria-labelledby={titleId}>
      <div className="eq-drawer-head">
        {inline && <span className="asset-profile-symbol"><EquipmentGlyph typeCode={detail?.profile.typeCode} size={44}/></span>}
        <h2 id={titleId}>{detail?.name ?? '设备详情'}</h2>
        <span className="eq-code">{detail?.code ?? equipmentId}{inline && detail && ' · ' + detail.workshopName}</span>
        {!inline && <button ref={closeRef} type="button" className="eq-drawer-close" onClick={onClose} aria-label="关闭详情">×</button>}
        <div className="eq-tabs" role="tablist" aria-label="设备详情分栏">
          <button type="button" className="eq-tab" role="tab" aria-selected={tab === 'profile'} onClick={() => setTab('profile')}>档案信息</button>
          <button type="button" className="eq-tab" role="tab" aria-selected={tab === 'sensors'} onClick={() => setTab('sensors')}>测点</button>
          <button type="button" className="eq-tab" role="tab" aria-selected={tab === 'suppliers'} onClick={() => setTab('suppliers')}>供应商</button>
          <button type="button" className="eq-tab" role="tab" aria-selected={tab === 'contracts'} onClick={() => setTab('contracts')}>维保合同</button>
          <button type="button" className="eq-tab" role="tab" aria-selected={tab === 'attachments'} onClick={() => setTab('attachments')}>附件</button>
          <button type="button" className="eq-tab" role="tab" aria-selected={tab === 'changes'} onClick={() => setTab('changes')}>变更记录</button>
        </div>
      </div>

      <div className="eq-drawer-body">
        {loading && <div className="eq-loading"><span className="eq-spinner" />正在读取设备详情…</div>}
        {!loading && error && <div className="eq-alert is-error">{error} 正在自动重试{detail ? '，暂时显示上次资料。' : '…'}</div>}
        {!loading && detail && (tab === 'profile'
          ? <ProfileTab detail={detail} options={options} />
          : tab === 'sensors'
            ? <SensorsTab equipmentId={equipmentId} refreshToken={refreshToken + linkedTabRevision} onChanged={() => { equipmentChanged(); onSensorsChanged?.(); }} />
            : tab === 'suppliers'
              ? <SupplierTab equipmentId={equipmentId} equipmentName={detail.name} equipmentCode={detail.code} refreshToken={refreshToken + linkedTabRevision} onChanged={equipmentChanged} />
              : tab === 'contracts'
                ? <ContractTab equipmentId={equipmentId} equipmentName={detail.name} equipmentCode={detail.code} refreshToken={refreshToken + linkedTabRevision} onChanged={equipmentChanged} />
                : tab === 'attachments'
                  ? <AttachmentTab equipmentId={equipmentId} equipmentName={detail.name} equipmentCode={detail.code} refreshToken={refreshToken + linkedTabRevision} onChanged={equipmentChanged} />
                  : <ChangesTab equipmentId={equipmentId} refreshToken={refreshToken} />)}
      </div>

      {detail && <div className="eq-drawer-foot">
        <button type="button" className="button" onClick={() => onEdit(detail)}>编辑档案</button>
        <button type="button" className="button" onClick={openConfirm}
          disabled={deleting}
          title="检查删除条件并删除误建设备档案">删除设备</button>
        <span className="eq-spacer" />
        <span className="eq-form-hint">当前版本 v{detail.version}</span>
      </div>}

      {confirming && detail && <EquipmentDeleteDialog detail={detail} checking={confirmChecking} syncing={checking} checkError={error}
        deleting={deleting} reason={reason} deleteError={deleteError} reasonError={deleteFields.reason}
        onReason={changeReason} onConfirm={submitDelete} onClose={() => setConfirming(false)}
        onTab={next => { setConfirming(false); setTab(next); setLinkedTabRevision(value => value + 1); }} />}
    </aside>
  </div>;
}
