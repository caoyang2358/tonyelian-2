import { useCallback, useEffect, useState } from 'react';
import { EquipmentGlyph } from '../../components/EquipmentGlyph';
import { Icon } from '../../components/Icon';
import { PageHeading } from '../../components/PageHeading';
import { api } from '../../lib/api';
import type { Equipment, EquipmentDetail, EquipmentPageResult, EquipmentQuery, Overview, ReferenceData } from '../../lib/api';
import { useAutoRefresh } from '../../lib/useAutoRefresh';
import { DeadlinePanel } from './DeadlinePanel';
import { EquipmentDetailDrawer } from './EquipmentDetailDrawer';
import { EquipmentFormDialog } from './EquipmentFormDialog';
import { isPlaceholderPerson } from './fieldLabels';
import { dueClass, dueHint } from './maintenanceDue';
import './equipment.css';

const PAGE_SIZE = 20;

function readableTime(value: string | null) {
  const date = value ? new Date(value) : null;
  return date && Number.isFinite(date.getTime()) ? date.toLocaleTimeString('zh-CN', {hour12: false}) : '尚未读取';
}

function statusClass(status: string | null): string {
  if (status === 'IN_USE') return 'is-in-use';
  if (status === 'STOPPED') return 'is-stopped';
  if (status === 'SCRAPPED') return 'is-scrapped';
  return '';
}

export interface EquipmentPageProps {
  initialEquipmentId?: string | null;
  overview: Overview | null;
  /** 仅重取页面顶部的档案/测点/车间统计，不重载设备列表。 */
  onStatsRefresh: () => void;
}

export function EquipmentPage({initialEquipmentId = null, overview, onStatsRefresh}: EquipmentPageProps) {
  const [options, setOptions] = useState<ReferenceData | null>(null);
  const [query, setQuery] = useState<EquipmentQuery>({page: 1, pageSize: PAGE_SIZE});
  const [keyword, setKeyword] = useState('');
  const [result, setResult] = useState<EquipmentPageResult | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [timestamp, setTimestamp] = useState<string | null>(null);
  const [localVersion, setLocalVersion] = useState(0);
  const [catalog, setCatalog] = useState(initialEquipmentId === null);
  const [selectedId, setSelectedId] = useState('');
  const [openId, setOpenId] = useState<string | null>(initialEquipmentId);
  const [formOpen, setFormOpen] = useState(false);
  const [formTarget, setFormTarget] = useState<EquipmentDetail | null>(null);
  const [notice, setNotice] = useState<{id: number; text: string} | null>(null);
  const [deadlineOpen, setDeadlineOpen] = useState(false);

  // 表单下拉选项只取一次；失败不阻塞列表，只让下拉退化。
  useEffect(() => {
    const controller = new AbortController();
    api.referenceData(controller.signal).then(response => setOptions(response.data)).catch(() => setOptions(null));
    return () => controller.abort();
  }, []);

  // 关键字输入停顿后再请求，避免逐字打接口。
  useEffect(() => {
    const timer = window.setTimeout(() => {
      setQuery(previous => previous.keyword === keyword ? previous : {...previous, keyword, page: 1});
    }, 300);
    return () => window.clearTimeout(timer);
  }, [keyword]);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true); setError(null);
    api.equipment(query, controller.signal)
      .then(response => {
        if (controller.signal.aborted) return;
        setResult(response.data); setTimestamp(response.timestamp); setLoading(false);
      })
      .catch((cause: unknown) => {
        if (controller.signal.aborted) return;
        setError(cause instanceof Error ? cause.message : '读取设备失败。'); setLoading(false);
      });
    return () => controller.abort();
  }, [query, localVersion]);

  const reload = useCallback(() => setLocalVersion(value => value + 1), []);

  // 页首不再放「刷新数据」按钮：切回标签页或窗口重新获得焦点时，列表与顶部统计各自对齐一次。
  // 本页的新增/更正/删除、抽屉里的测点增删都会即时触发重取，不依赖这个兜底。
  useAutoRefresh(() => { reload(); onStatsRefresh(); });

  // 操作结果只短暂停留：4.5 秒后自动收起，不再在页面上占一行等用户点「知道了」。
  useEffect(() => {
    if (!notice) return;
    const timer = window.setTimeout(() => setNotice(null), 4500);
    return () => window.clearTimeout(timer);
  }, [notice]);

  // 删除成功后：关抽屉、刷新列表与顶部统计、给出可读结果，避免用户不知道数据已变。
  const handleDeleted = useCallback((detail: EquipmentDetail) => {
    setOpenId(null);
    setNotice({id: Date.now(), text: `已删除设备 ${detail.code} · ${detail.name}，变更记录仍可追溯。`});
    setLocalVersion(value => value + 1);
    onStatsRefresh();
  }, [onStatsRefresh]);
  const rows: Equipment[] = result?.items ?? [];
  const selected = rows.find(row => row.id === selectedId) ?? rows[0];
  const groups = new Set(rows.map(row => row.workshopId));
  const total = result?.total ?? rows.length;
  const pageSize = result?.pageSize ?? PAGE_SIZE;
  const currentPage = result?.page ?? 1;
  const pageCount = Math.max(1, Math.ceil(total / pageSize));

  const patchQuery = (patch: Partial<EquipmentQuery>) => setQuery(previous => ({...previous, ...patch, page: 1}));
  const hasFilter = Boolean(keyword.trim() || query.workshopId || query.typeCode || query.managementStatus || query.enabled !== undefined);
  const clearFilters = () => { setKeyword(''); setQuery({page: 1, pageSize: PAGE_SIZE}); };

  const openCreate = () => { setFormTarget(null); setFormOpen(true); setNotice(null); };
  const openEdit = (detail: EquipmentDetail) => { setFormTarget(detail); setFormOpen(true); setNotice(null); };
  const closeForm = () => { setFormOpen(false); setFormTarget(null); };

  const handleSaved = (detail: EquipmentDetail, mode: 'create' | 'edit') => {
    closeForm();
    setSelectedId(detail.id);
    if (!catalog || mode === 'create') setOpenId(detail.id);
    setNotice({id: Date.now(), text: mode === 'create'
      ? `已新增 ${detail.name}，当前版本 v${detail.version}。`
      : `${detail.name} 已更正，当前版本 v${detail.version}。`});
    reload();
    // 设备档案数、关联测点与车间统计由 overview 聚合，新增/更正后一并重取，无需用户手动刷新。
    onStatsRefresh();
  };

  return <>
    <PageHeading title="设备管理" context="系统一 · 设备资产" description="从设备档案到测点与资料，查阅车间资产底账。" actions={<>
      <button type="button" className="button" onClick={() => setDeadlineOpen(true)}><Icon name="clock" size={15}/>期限提醒</button>
      <button type="button" className="button button-primary" onClick={openCreate}><Icon name="plus" size={15}/>新增设备</button>
    </>}/>
    <div className="asset-summary equipment-summary">
      <span><Icon name="equipment"/>设备档案 <b>{overview?.counts.productionEquipment ?? '—'}</b> 台</span>
      <span><Icon name="network"/>关联测点 <b>{overview?.counts.sensors ?? '—'}</b> 个</span>
      <span><Icon name="production"/>生产车间 <b>{overview?.counts.workshops ?? '—'}</b> 个</span>
    </div>
    <section className="equipment-panel" aria-label="生产设备档案" aria-busy={loading}>
      <div className="filters">
        <label className="search-field">
          <span className="visually-hidden">模糊搜索设备名称或编码</span>
          <Icon name="search" size={18} />
          <input type="search" placeholder="搜索设备名称、编码" value={keyword}
            title="按设备名称或编码模糊检索，输入其中几个字即可；多个词用空格分开，需同时命中"
            onChange={event => setKeyword(event.target.value)} />
        </label>
        <label className="select-field">
          <span>所属车间</span>
          <select value={query.workshopId ?? ''} onChange={event => patchQuery({workshopId: event.target.value || undefined})}>
            <option value="">全部车间</option>
            {(options?.workshops ?? []).map(item => <option value={item.id} key={item.id}>{item.name}</option>)}
          </select>
        </label>
        <label className="select-field">
          <span>设备类型</span>
          <select value={query.typeCode ?? ''} onChange={event => patchQuery({typeCode: event.target.value || undefined})}>
            <option value="">全部类型</option>
            {(options?.equipmentTypes ?? []).map(item => <option value={item.code} key={item.code}>{item.name}</option>)}
          </select>
        </label>
        <label className="select-field">
          <span>管理状态</span>
          <select value={query.managementStatus ?? ''} onChange={event => patchQuery({managementStatus: event.target.value || undefined})}>
            <option value="">全部状态</option>
            {(options?.equipmentManagementStatuses ?? []).map(item => <option value={item.code} key={item.code}>{item.name}</option>)}
          </select>
        </label>
        <label className="select-field">
          <span>启用状态</span>
          <select value={query.enabled === undefined ? '' : String(query.enabled)} onChange={event => patchQuery({enabled: event.target.value === '' ? undefined : event.target.value === 'true'})}>
            <option value="">全部</option>
            <option value="true">已启用</option>
            <option value="false">已停用</option>
          </select>
        </label>
        {hasFilter && <button className="reset-filter" type="button" onClick={clearFilters}>清除筛选</button>}
      </div>

      {error && <div className="state-error" role="alert">
        <div className="state-icon"><Icon name="alert" size={24} /></div>
        <div><h3>当前无法读取设备</h3><p>{error}</p>{result && <p>下方保留上次读取结果，尚未刷新。</p>}</div>
        <button className="button" type="button" onClick={reload} disabled={loading}>重试读取</button>
      </div>}

      {loading && !result
        ? <div className="loading-state" role="status"><span className="spinner" /><span>正在读取设备档案…</span><div className="skeleton-rows" aria-hidden="true">{[1, 2, 3, 4].map(row => <div key={row}><i /><i /><i /><i /></div>)}</div></div>
        : result && total === 0 && !hasFilter
          ? <div className="empty-state" role="status"><div className="empty-icon"><Icon name="equipment" size={30} /></div><h3>当前没有生产设备</h3><p>设备接口已返回，本次查询未发现设备记录。</p><button type="button" className="button" onClick={reload}>重新读取</button></div>
          : result && rows.length === 0
            ? <div className="empty-state" role="status"><div className="empty-icon"><Icon name="search" size={28} /></div><h3>没有匹配的设备</h3><p>试试其他名称、编码或筛选条件。</p><button type="button" className="button" onClick={clearFilters}>清除筛选</button></div>
            : result && <>
              {/* 两种视图回答不同问题：目录是「找到某台、看它是什么」，台账是「横向比对多台」；区别放在 title 里，不占版面。 */}
              <div className="asset-view-controls" aria-label="设备展示方式">
                <button type="button" aria-pressed={catalog} onClick={() => setCatalog(true)}
                  title="设备目录：按车间分组浏览，选中一台后右侧就地展开档案、测点与资料，适合逐台核对。">
                  设备目录
                </button>
                <button type="button" aria-pressed={!catalog} onClick={() => setCatalog(false)}
                  title="台账表格：一行一台的全字段清单，适合横向比对维保到期、责任人与状态。">
                  台账表格
                </button>
              </div>
              {catalog && selected ? <div className="asset-workbench">
                <section className="asset-directory" aria-label="设备目录">
                  <h2><Icon name="equipment" size={16}/>设备目录 <small>本页 {rows.length} 台</small></h2>
                  {Array.from(groups).map(id => {
                    const devices = rows.filter(row => row.workshopId === id);
                    return <section key={id}><h3>{devices[0].workshopName}<small>{devices.length} 台</small></h3>
                      {devices.map(row => <button type="button" key={row.id} aria-pressed={row.id === selected.id}
                        className="asset-entry" onClick={() => setSelectedId(row.id)}>
                        <span className="asset-symbol"><EquipmentGlyph typeCode={row.typeCode}/></span>
                        <span><strong>{row.name}</strong><small>{row.code} · {row.typeName ?? '类型待补'}</small></span>
                        <Icon name="arrow" size={12}/>
                      </button>)}
                    </section>;
                  })}
                </section>
                <EquipmentDetailDrawer key={selected.id} inline equipmentId={selected.id} options={options}
                  refreshToken={localVersion} onEdit={openEdit} onDeleted={handleDeleted} onSensorsChanged={onStatsRefresh}
                  onClose={() => setOpenId(null)}/>
              </div> :
              <div className="table-region" role="region" aria-label="生产设备表，可横向滚动" tabIndex={0}>
                <table>
                  <caption className="visually-hidden">设备档案列表，点击设备名称查看详情</caption>
                  <thead><tr>
                    <th scope="col" className="number-column">序号</th>
                    <th scope="col">设备名称 / 编码</th>
                    <th scope="col">所属车间</th>
                    <th scope="col">设备类型</th>
                    <th scope="col">管理状态</th>
                    <th scope="col">维保到期</th>
                    <th scope="col">责任人</th>
                  </tr></thead>
                  <tbody>{rows.map((row, index) => <tr key={row.id}>
                    <td className="row-number">{String((currentPage - 1) * pageSize + index + 1).padStart(2, '0')}</td>
                    <td>
                      <button type="button" className="eq-row-link" onClick={() => setOpenId(row.id)}>
                        <span className="device-symbol"><EquipmentGlyph typeCode={row.typeCode} size={28} /></span>
                        <span>
                          <strong>{row.name}</strong>
                          <span className="device-code"><span className="eq-id-tag">设备编码</span>{row.code}</span>
                        </span>
                      </button>
                    </td>
                    <td><span className="workshop-marker" />{row.workshopName}</td>
                    <td>{row.typeName ?? <span className="missing-value">待补</span>}</td>
                    <td>
                      <span className="eq-status-cell">
                        {row.managementStatus
                          ? <span className={`eq-badge ${statusClass(row.managementStatus)}`}>
                            {options?.equipmentManagementStatuses.find(item => item.code === row.managementStatus)?.name ?? row.managementStatus}
                          </span>
                          : <span className="missing-value">待补</span>}
                        <span className="eq-subtle">系统{row.enabled ? '已启用' : '已停用'}</span>
                      </span>
                    </td>
                    <td>
                      {row.maintenanceDueDate === null
                        ? <span className="eq-due-cell">
                          <span className="eq-due-date is-absent">待补</span>
                          <span className="eq-due-hint">期限未填</span>
                        </span>
                        : <span className="eq-due-cell">
                          <span className="eq-due-date">{row.maintenanceDueDate}</span>
                          <span className={`eq-due-hint ${dueClass(row.maintenanceExpiryState)}`}>{dueHint(row.maintenanceRemainingDays)}</span>
                        </span>}
                    </td>
                    <td>{isPlaceholderPerson(row.responsiblePerson)
                      ? <span className="missing-value">{row.responsiblePerson || '未指定'}</span>
                      : row.responsiblePerson}</td>
                  </tr>)}</tbody>
                </table>
              </div>
              }
              <div className="table-footer">
                <span role="status">共 {total} 台，第 {currentPage} / {pageCount} 页</span>
                <span className="eq-pager">
                  <button type="button" className="button button-small" onClick={() => setQuery(previous => ({...previous, page: currentPage - 1}))} disabled={loading || currentPage <= 1}>上一页</button>
                  <button type="button" className="button button-small" onClick={() => setQuery(previous => ({...previous, page: currentPage + 1}))} disabled={loading || currentPage >= pageCount}>下一页</button>
                  <span className="eq-read-time"><Icon name="clock" size={14} />最近读取 {readableTime(timestamp)}</span>
                </span>
              </div>
            </>}
    </section>

    {openId && <EquipmentDetailDrawer
      key={openId}
      equipmentId={openId}
      options={options}
      refreshToken={localVersion}
      onClose={() => setOpenId(null)}
      onEdit={openEdit}
      onDeleted={handleDeleted}
      onSensorsChanged={onStatsRefresh} />}

    {deadlineOpen && <DeadlinePanel onClose={() => setDeadlineOpen(false)} />}

    {formOpen && <EquipmentFormDialog
      key={formTarget?.id ?? 'create'}
      detail={formTarget}
      options={options}
      onClose={closeForm}
      onSaved={handleSaved} />}

    {notice && <div className="eq-toast" role="status" aria-live="polite" key={notice.id}>
      <span className="eq-toast-icon" aria-hidden="true"><Icon name="check" size={12} /></span>
      <span className="eq-toast-text">{notice.text}</span>
      <button type="button" className="eq-toast-close" onClick={() => setNotice(null)} aria-label="关闭提示">×</button>
    </div>}
  </>;
}
