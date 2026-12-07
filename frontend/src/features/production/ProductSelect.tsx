import {planningApi} from '../planning/planningApi';
import {useResource} from '../../lib/useResource';

async function loadProducts(signal: AbortSignal) {
  const first = await planningApi.materials(signal);
  const items = [...first.data.items];
  for (let page = 2; (page - 1) * first.data.pageSize < first.data.total; page++) {
    items.push(...(await planningApi.materials(signal, page)).data.items);
  }
  return {...first, data: items};
}

export function ProductSelect({workshopId, initialId}: {workshopId: string; initialId?: string}) {
  const products = useResource(loadProducts);
  const type = workshopId === '1' ? 'COPPER_ROD' : 'FINISHED_WIRE';
  const options = products.data?.filter(item => item.enabled && item.type === type) ?? [];
  const selected = options.some(item => item.materialId === initialId) ? initialId :
    options.length === 1 ? options[0].materialId : '';
  return <label className="select-field">计划产品
    <select name="materialId" key={workshopId + ':' + selected} defaultValue={selected} required>
      <option value="">{products.loading ? '正在读取产品…' : options.length ? '请选择产品规格' : '暂无可用规格'}</option>
      {options.map(row => <option key={row.materialId} value={row.materialId}>{row.name} · {row.specification}</option>)}
    </select>
    {products.error && <span role="alert">{products.error} <button type="button" onClick={products.reload}>重试</button></span>}
  </label>;
}
