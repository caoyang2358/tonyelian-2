import { useRef, useState } from 'react';
import type { IconName } from '../../components/Icon';
import { Icon } from '../../components/Icon';
import { EquipmentGlyph } from '../../components/EquipmentGlyph';
import { categories } from '../../lib/knowledgeApi';
import type { Article } from '../../lib/knowledgeApi';
import { plainText } from './richText';

export const categoryIcons: Record<string, IconName> = {
  INTRODUCTION: 'equipment', OPERATION_MAINTENANCE: 'operations', COMMON_FAULT: 'alert',
  TROUBLESHOOTING: 'search', REPAIR_CASE: 'document',
};

// 分类封面用设备线稿配主题图标，条目的适用设备始终以接口资料为准。
const coverMachines: Record<string, string> = {
  INTRODUCTION: 'MELTING_FURNACE', OPERATION_MAINTENANCE: 'ROLLING_MILL', COMMON_FAULT: 'HOLDING_FURNACE',
  TROUBLESHOOTING: 'DIAMETER_GAUGE', REPAIR_CASE: 'DRAWING_MACHINE',
};
export function CategoryCovers({value, counts, onChange}: {counts: Record<string, number>; value: string; onChange: (value: string) => void}) {
  return <section className="kb-catalog" aria-label="知识分类">
    <div className="kb-section-heading"><h3>知识分类</h3>
      <button className="button kb-all" type="button" aria-pressed={!value} onClick={() => onChange('')}>全部知识</button>
    </div>
    <div className="kb-covers">{Object.entries(categories).map(([code, name]) =>
      <button type="button" className="button kb-cover" data-category={code} aria-pressed={value === code} key={code}
        onClick={() => onChange(value === code ? '' : code)}>
        <span className="kb-cover-art"><EquipmentGlyph typeCode={coverMachines[code]} size={57}/><span className="kb-cover-seal"><Icon name={categoryIcons[code]} size={14}/></span></span>
        <span className="kb-cover-name">{name}<small className="kb-count">{counts[code] == null ? '—' : counts[code] + ' 篇'}</small><Icon name={value === code ? 'check' : 'arrow'} size={14}/></span>
      </button>)}</div>
  </section>;
}

export function KnowledgeShelf({items, total, scope, onRead}: {
  items: Article[]; total: number; scope: (id: string | null, type: string | null) => string; onRead: (id: string) => void;
}) {
  const [selected, setSelected] = useState('');
  const preview = useRef<HTMLElement>(null);
  const current = items.find(item => item.articleId === selected) ?? items[0];
  const date = (value: string) => new Date(value).toLocaleDateString('zh-CN');
  return <div className="kb-workbench">
    <section className="kb-results">
    <div className="kb-result-stats">
      <Icon name="knowledge" size={30}/>
      <div><small>匹配知识</small><strong>{total} <small>篇</small></strong></div>
      <div><small>本页案例</small><strong>{items.filter(item => item.category === 'REPAIR_CASE').length} <small>篇</small></strong></div>
      <div><small>本页引用资料</small><strong>{new Set(items.flatMap(item => item.attachmentIds)).size} <small>份</small></strong></div>
      <div><small>本页关联设备</small><strong>{new Set(items.map(item => item.equipmentId).filter(Boolean)).size} <small>台</small></strong></div>
    </div>
    <h2 className="kb-results-title">知识列表 <small>按更新时间排序</small></h2>
    <div className="kb-cards" aria-label="知识目录">{items.map(item =>
      <div className="kb-card" key={item.articleId} data-category={item.category} data-current={current.articleId === item.articleId}>
        <button type="button" className="button kb-card-select" aria-pressed={current.articleId === item.articleId}
          onClick={() => {
            setSelected(item.articleId);
            if (window.matchMedia('(max-width: 900px)').matches) preview.current?.scrollIntoView({block: 'center'});
          }}>
          <span className="kb-card-meta"><span className="kb-type-icon"><Icon name={categoryIcons[item.category] ?? 'knowledge'} size={20}/></span>
            <span>{categories[item.category]}<time dateTime={item.updatedAt}>{date(item.updatedAt)} 更新</time></span>
            {current.articleId === item.articleId && <small>✓ 当前阅读</small>}
          </span>
          <strong>{item.title}</strong>
          <span className="kb-card-summary">{item.faultPhenomenon || plainText(item.content).slice(0, 100)}</span>
        </button>
        <div className="kb-card-foot"><span className="kb-card-scope">{scope(item.equipmentId, item.equipmentType)}</span>
          <button className="button kb-read" type="button" data-article-id={item.articleId} aria-label={'阅读全文：' + item.title}
            onClick={() => onRead(item.articleId)}>阅读全文 <Icon name="arrow" size={12}/></button></div>
      </div>)}</div>
    </section>
    <aside className="kb-preview" ref={preview} aria-label="知识速览" data-category={current.category}>
      <div className="kb-preview-head"><Icon name="knowledge" size={18}/><h3>知识速览</h3></div>
      <div className="kb-preview-body">
        <span className="kb-category-line">{categories[current.category]}</span>
        <h4>{current.title}</h4><p className="kb-card-scope">{scope(current.equipmentId,current.equipmentType)}</p>
        {current.faultPhenomenon && <section><h5><Icon name="alert" size={15}/>故障现象</h5><p>{current.faultPhenomenon}</p></section>}
        <section><h5><Icon name="document" size={15}/>正文摘要</h5><p className="kb-excerpt">{plainText(current.content) || (current.content ? '正文含图文资料，可打开全文查阅。' : '暂无正文')}</p></section>
        {current.steps.length > 0 && <section><h5><Icon name="clipboard" size={15}/>执行步骤 · 共 {current.steps.length} 项</h5><ol>{current.steps.slice(0,2).map((step,i) => <li key={i}>{step}</li>)}</ol></section>}
        <button className="button button-primary" type="button" onClick={() => onRead(current.articleId)}>查看完整条目 <Icon name="arrow" size={14}/></button>
      </div>
    </aside>
  </div>;
}
